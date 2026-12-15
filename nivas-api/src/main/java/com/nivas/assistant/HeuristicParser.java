package com.nivas.assistant;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.nivas.catalog.LocalityRepository;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.search.SearchRequestBuilder;
import com.nivas.search.dto.SearchDtos.SearchRequest;

/**
 * Rule-based extraction over the domain's vocabulary.
 *
 * <p>Be precise about what this is: it is not a learned model. It recognises the
 * words this domain actually uses — "2bhk", "under 40k", "ready to move",
 * "bachelors", "east facing" — and turns them into filters. Anything it does not
 * recognise is handed to Elasticsearch as free text, where the relevance
 * machinery already does a decent job of "quiet", "near the park" and
 * "well-lit". So the whole is a hybrid: exact filters where the phrase is
 * unambiguous, scoring where it is not.
 *
 * <p>Three properties this has that a model does not: it costs nothing per
 * query, it is inspectable — every filter can be traced to the phrase that
 * produced it — and it cannot invent a constraint the user never asked for.
 * Silently narrowing someone's search to a city they never mentioned is a much
 * worse failure than admitting a phrase was not understood, which is why
 * anything unrecognised is reported back rather than dropped.
 */
@Component
public class HeuristicParser implements NaturalLanguageParser {

    /** "2bhk", "2 bhk", "3-bhk", and "2 bedroom". */
    private static final Pattern BHK = Pattern.compile(
            "(\\d+)\\s*[-\\s]?\\s*(?:bhk|bedrooms?|beds?|br)\\b");

    /**
     * Money, in the units Indians actually speak: 40k, 1.2cr, 50 lakh, 35000.
     *
     * <p>The suffix is what carries the magnitude, so it is captured separately
     * rather than folded into a number pattern that would read "1.2" as twelve
     * hundred thousand only by accident.
     */
    private static final Pattern MONEY = Pattern.compile(
            "(?:rs\\.?|inr|₹)?\\s*(\\d+(?:\\.\\d+)?)\\s*(k|l|lac|lakh|lakhs|cr|crore|crores)?\\b");

    /**
     * A money-shaped token, not arbitrary text.
     *
     * <p>These captures used to be {@code .{1,20}}, which is greedy and reaches
     * past the amount into whatever follows. "under 40k with parking" consumed
     * the word "parking" along with the price, so the amenity silently
     * disappeared; "between 30k and 60k in mumbai" swallowed the city. The
     * damage is invisible — the search still succeeds, just not the one the user
     * asked for.
     */
    private static final String AMOUNT =
            "((?:rs\\.?|inr|₹)?\\s*\\d+(?:\\.\\d+)?\\s*(?:k|l|lac|lakhs?|cr|crores?)?)";

    private static final Pattern UNDER = Pattern.compile(
            "(?:under|below|less than|upto|up to|within|max(?:imum)?|budget(?: of)?|cheaper than)\\s+"
                    + AMOUNT);

    private static final Pattern OVER = Pattern.compile(
            "(?:over|above|more than|at least|min(?:imum)?|starting(?: from)?)\\s+" + AMOUNT);

    private static final Pattern BETWEEN = Pattern.compile(
            "between\\s+" + AMOUNT + "\\s+(?:and|to|-)\\s+" + AMOUNT);

    /** Amenity phrasings that do not match the enum constant's own spelling. */
    private static final Map<String, Amenity> AMENITY_PHRASES = Map.ofEntries(
            Map.entry("parking", Amenity.PARKING),
            Map.entry("car park", Amenity.PARKING),
            Map.entry("lift", Amenity.LIFT),
            Map.entry("elevator", Amenity.LIFT),
            Map.entry("power backup", Amenity.POWER_BACKUP),
            Map.entry("generator", Amenity.POWER_BACKUP),
            Map.entry("security", Amenity.SECURITY),
            Map.entry("gym", Amenity.GYM),
            Map.entry("swimming pool", Amenity.SWIMMING_POOL),
            Map.entry("pool", Amenity.SWIMMING_POOL),
            Map.entry("clubhouse", Amenity.CLUBHOUSE),
            Map.entry("park", Amenity.PARK),
            Map.entry("gas pipeline", Amenity.GAS_PIPELINE),
            Map.entry("piped gas", Amenity.GAS_PIPELINE),
            Map.entry("24x7 water", Amenity.WATER_SUPPLY_24X7),
            Map.entry("water supply", Amenity.WATER_SUPPLY_24X7),
            Map.entry("rain water", Amenity.RAIN_WATER_HARVESTING),
            Map.entry("vastu", Amenity.VASTU_COMPLIANT),
            Map.entry("pet friendly", Amenity.PET_FRIENDLY),
            Map.entry("pets allowed", Amenity.PET_FRIENDLY),
            Map.entry("pet-friendly", Amenity.PET_FRIENDLY),
            Map.entry("wheelchair", Amenity.WHEELCHAIR_ACCESSIBLE),
            Map.entry("gated", Amenity.GATED_COMMUNITY),
            Map.entry("gated community", Amenity.GATED_COMMUNITY));

    private static final Map<String, PropertyType> TYPE_PHRASES = Map.ofEntries(
            Map.entry("apartment", PropertyType.APARTMENT),
            Map.entry("flat", PropertyType.APARTMENT),
            Map.entry("independent house", PropertyType.INDEPENDENT_HOUSE),
            Map.entry("villa", PropertyType.VILLA),
            Map.entry("plot", PropertyType.PLOT),
            Map.entry("land", PropertyType.PLOT),
            Map.entry("studio", PropertyType.STUDIO),
            Map.entry("penthouse", PropertyType.PENTHOUSE),
            Map.entry("office", PropertyType.OFFICE),
            Map.entry("shop", PropertyType.SHOP));

    private final LocalityRepository localityRepository;

    public HeuristicParser(LocalityRepository localityRepository) {
        this.localityRepository = localityRepository;
    }

    @Override
    public String name() {
        return "heuristic";
    }

    @Override
    public QueryIntent parse(String message, SearchRequest previous) {
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT).trim();
        QueryIntent.Builder intent = QueryIntent.from(text);

        /*
         * Refinement, not replacement: "actually make it 3 bedrooms" has to keep
         * the city and budget the user already gave.
         *
         * Unless the user signalled a fresh start. "villas in mumbai instead"
         * carried a ₹40k rental budget into a villa purchase and returned
         * nothing — technically a correct merge, and completely useless.
         */
        SearchRequest carried = isReset(text) ? null : previous;
        SearchRequestBuilder request = SearchRequestBuilder.from(carried);

        /*
         * Switching between renting and buying invalidates any price the user
         * gave earlier: ₹40,000 is a monthly rent and a derisory purchase
         * price, and keeping it guarantees an empty result set that looks like
         * "nothing available" rather than "that filter no longer makes sense".
         */
        if (carried != null && flipsListingType(text, carried)) {
            request.minPrice(null).maxPrice(null).maxPricePerSqft(null);
        }

        String residual = text;
        residual = applyListingType(residual, request, intent);
        residual = applyBedrooms(residual, request, intent);
        residual = applyBudget(residual, request, intent);
        residual = applyPlace(residual, request, intent);
        residual = applyPropertyType(residual, request, intent);
        residual = applyAmenities(residual, request, intent);
        residual = applyFurnishing(residual, request, intent);
        residual = applyQualities(residual, request, intent);

        /*
         * Whatever is left goes to Elasticsearch as free text rather than being
         * discarded. "quiet", "near the metro", "sunlit" cannot become filters,
         * but the description field is analysed and the relevance machinery
         * already handles them well.
         */
        // Control words steer the conversation; they are not things to search for.
        String leftover = tidy(removeAll(residual, RESET_PHRASES.toArray(String[]::new)));
        if (!leftover.isBlank()) {
            request.text(leftover);
            intent.unmatched(leftover);
        }

        List<String> understood = new ArrayList<>();
        QueryIntent draft = intent.build(request.build(), null);
        understood.addAll(draft.understood());

        return intent.build(request.build(), followUpFor(draft));
    }

    // -- extraction ----------------------------------------------------------

    private String applyListingType(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        if (containsAny(text, "for rent", "rental", "to rent", "renting", "on rent")) {
            request.listingType(ListingType.RENT);
            intent.understood("looking to rent");
            return removeAll(text, "for rent", "rental", "to rent", "renting", "on rent", "rent");
        }
        if (containsAny(text, "for sale", "to buy", "buying", "purchase", "buy")) {
            request.listingType(ListingType.SALE);
            intent.understood("looking to buy");
            return removeAll(text, "for sale", "to buy", "buying", "purchase", "buy", "sale");
        }
        return text;
    }

    private String applyBedrooms(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        Matcher m = BHK.matcher(text);
        Set<Short> found = new LinkedHashSet<>();
        while (m.find()) {
            short beds = Short.parseShort(m.group(1));
            if (beds >= 0 && beds <= 20) {
                found.add(beds);
            }
        }
        if (found.isEmpty()) {
            return text;
        }
        request.bedrooms(List.copyOf(found));
        intent.understood(found.size() == 1
                ? found.iterator().next() + " bedroom"
                : found + " bedrooms");
        return m.reset().replaceAll(" ");
    }

    private String applyBudget(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        Matcher between = BETWEEN.matcher(text);
        if (between.find()) {
            BigDecimal low = parseMoney(between.group(1));
            BigDecimal high = parseMoney(between.group(2));
            if (low != null && high != null) {
                request.minPrice(low.min(high)).maxPrice(low.max(high));
                intent.understood("budget %s to %s".formatted(plain(low.min(high)), plain(low.max(high))));
                return text.replace(between.group(0), " ");
            }
        }

        String result = text;
        Matcher under = UNDER.matcher(result);
        if (under.find()) {
            BigDecimal max = parseMoney(under.group(1));
            if (max != null) {
                request.maxPrice(max);
                intent.understood("budget up to " + plain(max));
                result = result.replace(under.group(0), " ");
            }
        }
        Matcher over = OVER.matcher(result);
        if (over.find()) {
            BigDecimal min = parseMoney(over.group(1));
            if (min != null) {
                request.minPrice(min);
                intent.understood("at least " + plain(min));
                result = result.replace(over.group(0), " ");
            }
        }
        return result;
    }

    /**
     * Locality first, then city.
     *
     * <p>Order matters: "koramangala" is far more specific than "bengaluru", and
     * matching the city first would leave the locality in the residual text
     * where it becomes a scoring hint rather than the filter the user meant.
     */
    private String applyPlace(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        String result = text;

        var localities = localityRepository.findAll();
        List<String> matchedSlugs = new ArrayList<>();
        String matchedCity = null;

        for (var locality : localities) {
            String name = locality.getName().toLowerCase(Locale.ROOT);
            if (name.length() >= 4 && result.contains(name)) {
                matchedSlugs.add(locality.getSlug());
                matchedCity = locality.getCity();
                result = result.replace(name, " ");
            }
        }
        if (!matchedSlugs.isEmpty()) {
            request.localitySlugs(matchedSlugs);
            intent.understood("in " + String.join(", ", matchedSlugs));
        }

        for (String cityName : localityRepository.findDistinctCities()) {
            String lower = cityName.toLowerCase(Locale.ROOT);
            if (result.contains(lower)) {
                request.city(cityName);
                intent.understood("in " + cityName);
                result = result.replace(lower, " ");
                matchedCity = null;
                break;
            }
        }
        // A locality implies its city, but only when the user did not name one.
        if (matchedCity != null) {
            request.city(matchedCity);
        }
        return result;
    }

    private String applyPropertyType(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        List<PropertyType> types = new ArrayList<>();
        String result = text;
        for (var entry : TYPE_PHRASES.entrySet()) {
            if (result.contains(entry.getKey())) {
                types.add(entry.getValue());
                // Plural-aware: a plain replace of "villa" in "villas" leaves a
                // stray "s" behind, which then reaches the index as free text.
                result = result.replaceAll("\\b" + java.util.regex.Pattern.quote(entry.getKey()) + "s?\\b", " ");
            }
        }
        if (!types.isEmpty()) {
            request.propertyTypes(types.stream().distinct().toList());
            intent.understood("type: " + types.stream().distinct().map(Enum::name).toList());
        }
        return result;
    }

    private String applyAmenities(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        List<Amenity> found = new ArrayList<>();
        String result = text;
        // Longest phrase first, so "swimming pool" is not consumed by "pool".
        List<String> phrases = new ArrayList<>(AMENITY_PHRASES.keySet());
        phrases.sort((a, b) -> b.length() - a.length());

        for (String phrase : phrases) {
            if (result.contains(phrase)) {
                found.add(AMENITY_PHRASES.get(phrase));
                result = result.replace(phrase, " ");
            }
        }
        if (!found.isEmpty()) {
            List<Amenity> distinct = found.stream().distinct().toList();
            request.amenities(distinct);
            intent.understood("must have: " + distinct.stream().map(Enum::name).toList());
        }
        return result;
    }

    private String applyFurnishing(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        if (text.contains("semi furnished") || text.contains("semi-furnished")) {
            request.furnishing(List.of(Furnishing.SEMI_FURNISHED));
            intent.understood("semi-furnished");
            return removeAll(text, "semi furnished", "semi-furnished");
        }
        if (text.contains("unfurnished")) {
            request.furnishing(List.of(Furnishing.UNFURNISHED));
            intent.understood("unfurnished");
            return removeAll(text, "unfurnished");
        }
        if (text.contains("fully furnished") || text.contains("furnished")) {
            request.furnishing(List.of(Furnishing.FULLY_FURNISHED));
            intent.understood("fully furnished");
            return removeAll(text, "fully furnished", "furnished");
        }
        return text;
    }

    /** The remaining single-phrase toggles. */
    private String applyQualities(String text, SearchRequestBuilder request, QueryIntent.Builder intent) {
        String result = text;

        if (containsAny(result, "ready to move", "ready-to-move", "immediate possession")) {
            request.possessionStatuses(List.of(PossessionStatus.READY_TO_MOVE));
            intent.understood("ready to move in");
            result = removeAll(result, "ready to move", "ready-to-move", "immediate possession");
        } else if (containsAny(result, "under construction", "new launch")) {
            request.possessionStatuses(List.of(
                    PossessionStatus.UNDER_CONSTRUCTION, PossessionStatus.NEW_LAUNCH));
            intent.understood("under construction or newly launched");
            result = removeAll(result, "under construction", "new launch");
        }

        if (containsAny(result, "bachelor", "bachelors")) {
            request.tenantPreference(TenantPreference.BACHELORS);
            intent.understood("open to bachelors");
            result = removeAll(result, "bachelors", "bachelor");
        } else if (result.contains("family")) {
            request.tenantPreference(TenantPreference.FAMILY);
            intent.understood("suitable for a family");
            result = removeAll(result, "family");
        }

        for (Facing facing : Facing.values()) {
            String phrase = facing.name().toLowerCase(Locale.ROOT).replace('_', ' ') + " facing";
            if (result.contains(phrase)) {
                request.facings(List.of(facing));
                intent.understood(phrase);
                result = result.replace(phrase, " ");
                break;
            }
        }

        if (containsAny(result, "verified", "verified only")) {
            request.verifiedOnly(true);
            intent.understood("verified listings only");
            result = removeAll(result, "verified only", "verified");
        }
        if (containsAny(result, "rera", "rera approved")) {
            request.reraApprovedOnly(true);
            intent.understood("RERA registered");
            result = removeAll(result, "rera approved", "rera");
        }
        if (containsAny(result, "price drop", "price reduced", "reduced price", "discounted")) {
            request.priceReducedOnly(true);
            intent.understood("recently reduced in price");
            result = removeAll(result, "price drop", "price reduced", "reduced price", "discounted");
        }
        if (containsAny(result, "not ground floor", "no ground floor", "above ground floor")) {
            request.notGroundFloor(true);
            intent.understood("not on the ground floor");
            result = removeAll(result, "not ground floor", "no ground floor", "above ground floor");
        }
        return result;
    }

    // -- helpers -------------------------------------------------------------

    /**
     * Reads money the way it is spoken here.
     *
     * <p>"40k" is forty thousand, "50 lakh" is five million, "1.2cr" is twelve
     * million. A bare number is taken at face value. Getting this wrong by a
     * factor of a hundred would silently return an empty result set, which is
     * why the suffix is captured rather than inferred from magnitude.
     */
    static BigDecimal parseMoney(String fragment) {
        if (fragment == null) {
            return null;
        }
        Matcher m = MONEY.matcher(fragment.trim());
        if (!m.find()) {
            return null;
        }
        BigDecimal amount = new BigDecimal(m.group(1));
        String suffix = m.group(2);
        if (suffix == null) {
            return amount;
        }
        return switch (suffix) {
            case "k" -> amount.multiply(BigDecimal.valueOf(1_000));
            case "l", "lac", "lakh", "lakhs" -> amount.multiply(BigDecimal.valueOf(100_000));
            case "cr", "crore", "crores" -> amount.multiply(BigDecimal.valueOf(10_000_000));
            default -> amount;
        };
    }

    /** Asked only when the sentence gave nothing to narrow on. */
    private static String followUpFor(QueryIntent draft) {
        if (!draft.isVague()) {
            return null;
        }
        return "Tell me a city or locality and roughly your budget, and I can narrow this down.";
    }

    private static boolean containsAny(String text, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String removeAll(String text, String... needles) {
        String result = text;
        for (String needle : needles) {
            result = result.replace(needle, " ");
        }
        return result;
    }

    /**
     * Strips connective tissue so only meaningful words reach the index.
     *
     * <p>Without this, "actually make it under 3cr" leaves "actually make it" as
     * the free-text query — which then ranks results by words nobody was
     * searching for, and reports them back as though they were part of the
     * request. Conversational filler is noise, not intent.
     */
    private static String tidy(String text) {
        return text.replaceAll("[,;]+", " ")
                .replaceAll("\\b(?:with|and|in|near|a|an|the|for|me|my|i|we|us|want|wanted|need|needs"
                        + "|looking|look|please|show|find|get|give|actually|make|made|it|its|that|this"
                        + "|is|are|am|be|can|could|would|should|like|prefer|maybe|some|any|around"
                        + "|somewhere|something|anything|place|places|home|homes|house|property"
                        + "|properties|listing|listings|option|options|available|there|of|to|at|on"
                        + "|but|or|also|just|really|very)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String plain(BigDecimal value) {
        return "₹" + value.stripTrailingZeros().toPlainString();
    }

    private static final List<String> RESET_PHRASES = List.of(
            "instead", "start over", "start again", "forget that", "forget it",
            "new search", "never mind", "nevermind", "scratch that", "reset");

    /** Whether the user is starting a new search rather than narrowing this one. */
    private static boolean isReset(String text) {
        return RESET_PHRASES.stream().anyMatch(text::contains);
    }

    /** Whether this message switches between renting and buying. */
    private static boolean flipsListingType(String text, SearchRequest previous) {
        if (previous.listingType() == null) {
            return false;
        }
        boolean nowRent = containsAny(text, "for rent", "rental", "to rent", "renting", "on rent");
        boolean nowBuy = containsAny(text, "for sale", "to buy", "buying", "purchase");
        return (nowRent && previous.listingType() == ListingType.SALE)
                || (nowBuy && previous.listingType() == ListingType.RENT);
    }

}
