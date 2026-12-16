package com.nivas.savedsearch;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.savedsearch.sponsor.AlertSponsor;
import com.nivas.searchclient.SearchDtos.SearchRequest;

/**
 * The parameters of a {@code saved_search.alert} (F-17): up to six homes as
 * cards, "See all N matches" on {@code /search}, "Manage alerts", and the
 * signed unsubscribe token. notification-service owns the wording and layout.
 *
 * <p>Parameters are flat strings (the {@code NotificationRequested} contract),
 * so each card is {@code homes.<i>.<field>}. What never goes in: the seller's
 * phone or name (the replica does not have them), and anything about the
 * recipient: URLs are site paths built from the criteria, and the token names
 * the saved search only, not the user.
 */
@Component
public class AlertComposer {

    /** Cards in one email (F-17). */
    static final int MAX_HOMES = 6;
    static final String MANAGE_PATH = "/saved-searches";

    private final ListingRefRepository listings;
    private final SignedTokens tokens;

    public AlertComposer(ListingRefRepository listings, SignedTokens tokens) {
        this.listings = listings;
        this.tokens = tokens;
    }

    /**
     * @param totalCount how many listings match in all, when the caller knows (the
     *                   sweep and digests do; an instant alert does not)
     */
    public Map<String, String> compose(SavedSearch saved, SearchRequest criteria, List<AlertMatch> matches,
            Long totalCount) {
        List<AlertMatch> cards = withRefs(matches);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("savedSearchId", saved.getId().toString());
        params.put("savedSearchName", saved.getName());
        params.put("frequency", saved.getAlertFrequency().name());
        // The in-app item opens the manage page; the email adds the cards' own links.
        params.put("url", MANAGE_PATH);
        params.put("manageUrl", MANAGE_PATH);
        params.put("matchCount", Integer.toString(matches.size()));
        if (totalCount != null && totalCount > 0) {
            params.put("totalCount", Long.toString(Math.max(totalCount, matches.size())));
        }
        if (criteria != null) {
            params.put("searchUrl", searchPath(criteria));
        }
        params.put("listingIds", matches.stream().map(m -> m.listingId().toString()).collect(Collectors.joining(",")));
        params.put("headline", Objects.toString(matches.getFirst().title(), ""));
        params.put("listings", cards.stream().limit(MAX_HOMES).map(AlertComposer::describe)
                .collect(Collectors.joining("\n")));
        for (int i = 0; i < Math.min(MAX_HOMES, cards.size()); i++) {
            AlertMatch home = cards.get(i);
            String prefix = "homes." + i + ".";
            put(params, prefix + "id", home.listingId().toString());
            put(params, prefix + "ref", home.ref());
            put(params, prefix + "title", home.title());
            put(params, prefix + "price", price(home.price(), home.listingType()));
            put(params, prefix + "bedrooms", home.bedrooms() == null ? null : home.bedrooms() + " BHK");
            put(params, prefix + "locality", place(home));
            put(params, prefix + "imageUrl", image(home.coverImageUrl()));
            params.put(prefix + "badge", home.priceReduced() ? "Price reduced" : "New");
        }
        params.put("unsubscribeToken", unsubscribeToken(saved));
        return params;
    }

    /**
     * {@code promotion.*} (§3.15): the sponsored card for the email (shown after
     * the matched homes, labelled "Promoted", linking to {@code /r/{emailToken}})
     * and the raw fields notification-service returns in the in-app item's
     * {@code promotion} block with {@code inAppToken} (§3.16).
     */
    static Map<String, String> promotion(AlertSponsor.Sponsor s) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("promotion.surface", "ALERT_EMAIL");
        params.put("promotion.placementId", s.placementId().toString());
        params.put("promotion.listingId", s.listingId().toString());
        put(params, "promotion.creativeSlot", s.creativeSlot());
        params.put("promotion.emailToken", s.emailToken());
        params.put("promotion.inAppToken", s.inAppToken());
        put(params, "promotion.ref", s.ref());
        put(params, "promotion.slug", s.slug());
        put(params, "promotion.title", s.title());
        put(params, "promotion.price", s.price() == null ? null : s.price().toPlainString());
        put(params, "promotion.priceText", price(s.price(), s.listingType()));
        put(params, "promotion.bedrooms", s.bedrooms() == null ? null : s.bedrooms().toString());
        put(params, "promotion.localityName", s.localityName());
        put(params, "promotion.city", s.city());
        put(params, "promotion.coverImageUrl", image(s.coverImageUrl()));
        return params;
    }

    /** DEC-16 token: names the saved search only; the scope (this search or all) is chosen on the page. */
    String unsubscribeToken(SavedSearch saved) {
        return tokens.sign(SignedTokens.UNSUBSCRIBE, Map.of(AlertUnsubscribe.SEARCH_CLAIM, saved.getId().toString()),
                SignedTokens.UNSUBSCRIBE_TTL);
    }

    /** The replica's public ref (and fresher card fields) for matches that came from search. */
    private List<AlertMatch> withRefs(List<AlertMatch> matches) {
        List<UUID> missing = matches.stream().filter(m -> m.ref() == null).map(AlertMatch::listingId).toList();
        if (missing.isEmpty()) {
            return matches;
        }
        Map<UUID, ListingRef> replica = listings.findByIdIn(missing).stream()
                .collect(Collectors.toMap(ListingRef::getId, Function.identity()));
        List<AlertMatch> out = new ArrayList<>(matches.size());
        for (AlertMatch m : matches) {
            ListingRef ref = replica.get(m.listingId());
            out.add(ref == null || m.ref() != null ? m : from(ref, m));
        }
        return out;
    }

    /** A card from the replica, keeping what the match had where the replica has nothing. */
    static AlertMatch from(ListingRef ref, AlertMatch fallback) {
        return new AlertMatch(ref.getId(), first(ref.getTitle(), fallback == null ? null : fallback.title()),
                ref.getPrice() != null ? ref.getPrice() : fallback == null ? null : fallback.price(),
                first(ref.getLocalityName(), fallback == null ? null : fallback.localityName()),
                first(ref.getCity(), fallback == null ? null : fallback.city()),
                ref.getBedrooms() != null ? ref.getBedrooms() : fallback == null ? null : fallback.bedrooms(),
                first(ref.getListingType(), fallback == null ? null : fallback.listingType()),
                first(ref.getCoverImageUrl(), fallback == null ? null : fallback.coverImageUrl()),
                ref.getPriceDropPercent() != null ? ref.getPriceDropPercent()
                        : fallback == null ? null : fallback.priceDropPercent(),
                ref.getRef());
    }

    /**
     * {@code /search} with the saved criteria's main filters, so "See all"
     * shows what the person saved. Only criteria, never anything about them.
     */
    static String searchPath(SearchRequest c) {
        List<String> query = new ArrayList<>();
        add(query, "city", c.city());
        add(query, "q", c.q());
        add(query, "listingType", c.listingType() == null ? null : c.listingType().name());
        addAll(query, "localitySlugs", c.localitySlugs());
        addAll(query, "propertyTypes", names(c.propertyTypes()));
        addAll(query, "bedrooms", c.bedrooms());
        add(query, "minPrice", c.minPrice() == null ? null : c.minPrice().toPlainString());
        add(query, "maxPrice", c.maxPrice() == null ? null : c.maxPrice().toPlainString());
        addAll(query, "furnishing", names(c.furnishing()));
        return query.isEmpty() ? "/search" : "/search?" + String.join("&", query);
    }

    /** Indian notation: rent per month in full ("₹45,000/month"); sale prices in lakh or crore. */
    static String price(BigDecimal amount, String listingType) {
        if (amount == null || amount.signum() <= 0) {
            return null;
        }
        if ("RENT".equals(listingType)) {
            return "₹" + grouped(amount.setScale(0, RoundingMode.HALF_UP)) + "/month";
        }
        BigDecimal crore = BigDecimal.valueOf(10_000_000);
        BigDecimal lakh = BigDecimal.valueOf(100_000);
        if (amount.compareTo(crore) >= 0) {
            return "₹" + amount.divide(crore, 2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " Cr";
        }
        if (amount.compareTo(lakh) >= 0) {
            return "₹" + amount.divide(lakh, 2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " L";
        }
        return "₹" + grouped(amount.setScale(0, RoundingMode.HALF_UP));
    }

    /** 1234567 → 12,34,567. */
    static String grouped(BigDecimal whole) {
        String digits = whole.toPlainString();
        if (digits.length() <= 3) {
            return digits;
        }
        String last3 = digits.substring(digits.length() - 3);
        String rest = digits.substring(0, digits.length() - 3);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < rest.length(); i++) {
            if (i > 0 && (rest.length() - i) % 2 == 0) {
                out.append(',');
            }
            out.append(rest.charAt(i));
        }
        return out.append(',').append(last3).toString();
    }

    /** Listing photos only, over https, with no per-recipient query (T-06). */
    static String image(String url) {
        return url != null && url.startsWith("https://") && !url.contains("?") ? url : null;
    }

    private static String place(AlertMatch m) {
        if (m.localityName() != null && m.city() != null) {
            return m.localityName() + ", " + m.city();
        }
        return m.localityName() != null ? m.localityName() : m.city();
    }

    private static String describe(AlertMatch match) {
        StringBuilder line = new StringBuilder(Objects.toString(match.title(), "A new listing"));
        String place = match.localityName() != null ? match.localityName() : match.city();
        if (place != null) {
            line.append(" — ").append(place);
        }
        String price = price(match.price(), match.listingType());
        if (price != null) {
            line.append(" — ").append(price);
        }
        return line.toString();
    }

    private static String first(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static void put(Map<String, String> params, String key, String value) {
        if (value != null && !value.isBlank()) {
            params.put(key, value);
        }
    }

    private static void add(List<String> query, String name, String value) {
        if (value != null && !value.isBlank()) {
            query.add(name + "=" + URLEncoder.encode(value.strip(), StandardCharsets.UTF_8));
        }
    }

    private static void addAll(List<String> query, String name, Collection<?> values) {
        if (values != null) {
            values.stream().filter(Objects::nonNull).map(Object::toString).forEach(v -> add(query, name, v));
        }
    }

    private static List<String> names(Collection<? extends Enum<?>> values) {
        return values == null ? null : values.stream().filter(Objects::nonNull).map(Enum::name)
                .map(n -> n.toUpperCase(Locale.ROOT)).toList();
    }
}
