package com.nivas.promoted;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.stereotype.Service;

import com.nivas.common.Slugs;
import com.nivas.places.PlacesClient;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.placement.PlacementClient.LivePlacement;
import com.nivas.promoted.PromotedDtos.AlertItem;
import com.nivas.promoted.PromotedDtos.Context;
import com.nivas.promoted.PromotedDtos.InternalPromotedRequest;
import com.nivas.promoted.PromotedDtos.InternalPromotedResponse;
import com.nivas.promoted.PromotedDtos.PromotedItem;
import com.nivas.promoted.PromotedDtos.PromotedResponse;
import com.nivas.promoted.PromotedDtos.Served;
import com.nivas.promoted.PromotedFill.Candidate;
import com.nivas.promoted.PromotedFill.Filled;
import com.nivas.promoted.PromotionTokens.Channel;
import com.nivas.search.PropertyQueryBuilder;
import com.nivas.search.PropertySearchService;
import com.nivas.search.PropertySummaryMapper;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.web.SearchApiException;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import jakarta.annotation.PreDestroy;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Promoted serving (BE2-15; §3.10, §A4.3–§A4.6).
 *
 * <p>A paid listing is served only if it would also be found by the page's own
 * organic query: that query is built by the same {@link PropertyQueryBuilder}
 * as {@code /api/v1/search} and used here as a filter, together with the live
 * placement ids for the surface, {@code status=ACTIVE} and the surface's scope
 * (PL-1, PL-2, PL-3). Nothing else ever fills a slot. Organic search is not
 * touched by any of this (PL-5).
 *
 * <p>Live placements come from monetization through a 30 s cache. When they
 * cannot be had within the timeout (300 ms), the answer is empty arrays with a
 * short cache: a slow billing service must never slow a search page.
 */
@Service
public class PromotedService {

    private static final Logger log = LoggerFactory.getLogger(PromotedService.class);

    public static final String ALERT_EMAIL = "ALERT_EMAIL";

    /** Property-type groups a similar-homes advertiser may appear in (F-06). */
    private static final List<Set<String>> TYPE_GROUPS = List.of(
            Set.of("APARTMENT", "PENTHOUSE"),
            Set.of("INDEPENDENT_HOUSE", "VILLA"),
            Set.of("STUDIO"),
            Set.of("PLOT"));

    /** Types for which a bedroom count says nothing. */
    private static final Set<String> NO_BEDROOM_MATCH = Set.of("STUDIO", "PLOT");

    private static final BigDecimal RAIL_PRICE_LOW = new BigDecimal("0.75");
    private static final BigDecimal RAIL_PRICE_HIGH = new BigDecimal("1.25");

    private final PlacementInventory inventory;
    private final PlacesClient places;
    private final PropertyQueryBuilder queryBuilder;
    private final PropertySearchService searchService;
    private final ElasticsearchOperations operations;
    private final PromotionTokens tokens;
    private final Duration timeout;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /** Saved-search criteria: lists may be stored as single values, and unknown keys are someone else's. */
    private final JsonMapper criteriaMapper = JsonMapper.builder()
            .enable(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public PromotedService(PlacementInventory inventory, PropertyQueryBuilder queryBuilder,
            PropertySearchService searchService, ElasticsearchOperations operations, PromotionTokens tokens,
            PromotedProperties properties, PlacesClient places) {
        this.places = places;
        this.inventory = inventory;
        this.queryBuilder = queryBuilder;
        this.searchService = searchService;
        this.operations = operations;
        this.tokens = tokens;
        this.timeout = properties.monetizationTimeout();
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    // -- GET /api/v1/search/promoted --------------------------------------------

    public Served<PromotedResponse> serve(String surfacesParam, String forListing, SearchRequest request) {
        Set<PromotedSurface> surfaces = PromotedSurface.parse(surfacesParam);
        boolean rail = surfaces.contains(PromotedSurface.SIMILAR_RAIL);
        boolean hasListing = forListing != null && !forListing.isBlank();
        if (rail && surfaces.size() > 1) {
            throw SearchApiException.invalidParameter("surfaces",
                    "SIMILAR_RAIL cannot be mixed with other surfaces");
        }
        if (rail && !hasListing) {
            throw SearchApiException.invalidParameter("forListing", "SIMILAR_RAIL needs forListing");
        }
        if (!rail && hasListing) {
            throw SearchApiException.invalidParameter("forListing", "forListing goes with SIMILAR_RAIL only");
        }

        request.requireCompleteGeo();
        request.requireValidGeo();
        request.requireConsistentRanges();

        if (rail) {
            return similarRail(parseId(forListing));
        }
        if (request.city() == null || request.city().isBlank()) {
            throw SearchApiException.invalidParameter("city", "city is required");
        }
        return listSurfaces(surfaces, searchService.withCanonicalCity(request));
    }

    private Served<PromotedResponse> listSurfaces(Set<PromotedSurface> surfaces, SearchRequest request) {
        String citySlug = Slugs.slugify(request.city());
        // Echoed and served by its canonical slug; an unknown locality is null,
        // so LOCALITY_TOP is empty for it (B2-W1-5).
        String single = singleLocality(request.localitySlugs());
        String locality = single == null || citySlug.isEmpty() ? null : places.canonicalLocality(citySlug, single);
        Context context = new Context(citySlug.isEmpty() ? null : citySlug, locality,
                request.listingType() == null ? null : request.listingType().name());
        if (citySlug.isEmpty()) {
            return new Served<>(PromotedResponse.empty(context), false);
        }

        // A surface whose own requirement is missing is silently empty (§3.10).
        Map<PromotedSurface, String> scopes = new LinkedHashMap<>();
        if (surfaces.contains(PromotedSurface.LOCALITY_TOP) && locality != null) {
            scopes.put(PromotedSurface.LOCALITY_TOP, locality);
        }
        if (surfaces.contains(PromotedSurface.SEARCH_TOP) && request.listingType() != null) {
            scopes.put(PromotedSurface.SEARCH_TOP, citySlug);
        }
        if (surfaces.contains(PromotedSurface.SEARCH_SIDEBAR)) {
            scopes.put(PromotedSurface.SEARCH_SIDEBAR, citySlug);
        }
        if (scopes.isEmpty()) {
            return new Served<>(PromotedResponse.empty(context), false);
        }

        Map<PromotedSurface, List<LivePlacement>> live = liveAll(scopes);
        if (live == null) {
            return new Served<>(PromotedResponse.empty(context), true);
        }

        Map<String, PropertyDocument> eligible = eligibleDocuments(live.values(), queryBuilder.build(request), null);

        Filled filled = PromotedFill.fill(
                candidates(PromotedSurface.LOCALITY_TOP, live, scopes, eligible,
                        doc -> Objects.equals(doc.getLocalitySlug(), scopes.get(PromotedSurface.LOCALITY_TOP))),
                candidates(PromotedSurface.SEARCH_TOP, live, scopes, eligible,
                        doc -> Objects.equals(doc.getCitySlug(), citySlug)),
                candidates(PromotedSurface.SEARCH_SIDEBAR, live, scopes, eligible,
                        doc -> Objects.equals(doc.getCitySlug(), citySlug)),
                List.of(),
                ThreadLocalRandom.current());

        return new Served<>(new PromotedResponse(context, items(filled.top(), eligible),
                items(filled.sidebar(), eligible), List.of()), false);
    }

    private Served<PromotedResponse> similarRail(UUID listingId) {
        PropertyDocument viewed = operations.get(listingId.toString(), PropertyDocument.class);
        if (viewed == null) {
            return new Served<>(PromotedResponse.empty(Context.NONE), false);
        }
        Context context = new Context(viewed.getCitySlug(), null, viewed.getListingType());
        Set<String> group = TYPE_GROUPS.stream()
                .filter(types -> types.contains(viewed.getPropertyType()))
                .findFirst()
                .orElse(Set.of());
        // No conquest on a listing that is not live, on commercial listings (no
        // group) or on one whose seller opted out (F-46).
        if (!PropertyStatus.ACTIVE.name().equals(viewed.getStatus()) || group.isEmpty()
                || Boolean.TRUE.equals(viewed.getConquestOptOut()) || viewed.getCitySlug() == null) {
            return new Served<>(PromotedResponse.empty(context), false);
        }

        Map<PromotedSurface, String> scopes = Map.of(PromotedSurface.SIMILAR_RAIL, viewed.getCitySlug());
        Map<PromotedSurface, List<LivePlacement>> live = liveAll(scopes);
        if (live == null) {
            return new Served<>(PromotedResponse.empty(context), true);
        }

        Map<String, PropertyDocument> eligible = eligibleDocuments(live.values(), similarTo(viewed, group), null);
        Filled filled = PromotedFill.fill(List.of(), List.of(), List.of(),
                candidates(PromotedSurface.SIMILAR_RAIL, live, scopes, eligible, doc -> true),
                ThreadLocalRandom.current());
        return new Served<>(new PromotedResponse(context, List.of(), List.of(), items(filled.rail(), eligible)),
                false);
    }

    /** The F-06 rule set: same city and listing type, comparable type, size and price, another seller. */
    private Query similarTo(PropertyDocument viewed, Set<String> group) {
        BoolQuery.Builder bool = new BoolQuery.Builder()
                .filter(term("citySlug", viewed.getCitySlug()))
                .filter(term("listingType", viewed.getListingType()))
                .filter(terms("propertyType", group))
                .mustNot(term("id", viewed.getId()));
        if (viewed.getOwnerId() != null) {
            bool.mustNot(term("ownerId", viewed.getOwnerId()));
        }
        if (viewed.getBedrooms() != null && !NO_BEDROOM_MATCH.contains(viewed.getPropertyType())) {
            int bedrooms = viewed.getBedrooms();
            bool.filter(Query.of(q -> q.range(r -> r.number(n -> n.field("bedrooms")
                    .gte((double) bedrooms - 1).lte((double) bedrooms + 1)))));
        }
        if (viewed.getPrice() != null) {
            double low = viewed.getPrice().multiply(RAIL_PRICE_LOW).doubleValue();
            double high = viewed.getPrice().multiply(RAIL_PRICE_HIGH).doubleValue();
            bool.filter(Query.of(q -> q.range(r -> r.number(n -> n.field("price").gte(low).lte(high)))));
        }
        return Query.of(q -> q.bool(bool.build()));
    }

    // -- POST /internal/search/promoted -----------------------------------------

    public InternalPromotedResponse alert(InternalPromotedRequest body) {
        if (body == null || body.surfaces() == null || body.surfaces().size() != 1
                || !ALERT_EMAIL.equals(body.surfaces().get(0))) {
            throw SearchApiException.invalidParameter("surfaces", "Only [\"ALERT_EMAIL\"] is served here");
        }
        SearchRequest criteria = criteria(body.criteria());
        criteria.requireConsistentRanges();
        criteria = searchService.withCanonicalCity(criteria);

        List<LivePlacement> live = liveNational();
        if (live == null || live.isEmpty()) {
            return InternalPromotedResponse.NONE;
        }

        Query excluded = exclusions(body.excludeListingIds(), body.excludeOwnerId());
        Map<String, PropertyDocument> eligible = eligibleDocuments(List.of(live), queryBuilder.build(criteria),
                excluded);
        List<Candidate> candidates = live.stream()
                .filter(p -> eligible.containsKey(p.listingId().toString()))
                .map(p -> new Candidate(ALERT_EMAIL, p.placementId(), p.listingId(), ""))
                .toList();
        if (candidates.isEmpty()) {
            return InternalPromotedResponse.NONE;
        }
        Candidate chosen = PromotedFill.shuffled(candidates, ThreadLocalRandom.current()).get(0);
        PropertyDocument doc = eligible.get(chosen.listingId().toString());
        return new InternalPromotedResponse(List.of(new AlertItem(ALERT_EMAIL, 1,
                PromotedSurface.creativeSlot(ALERT_EMAIL, 1), chosen.placementId(),
                tokens.sign(chosen.placementId(), ALERT_EMAIL, chosen.listingId(), "", 1, Channel.EMAIL),
                tokens.sign(chosen.placementId(), ALERT_EMAIL, chosen.listingId(), "", 1, Channel.INAPP),
                PropertySummaryMapper.toSummary(doc))));
    }

    private SearchRequest criteria(Map<String, Object> criteria) {
        try {
            SearchRequest parsed = criteriaMapper.convertValue(criteria == null ? Map.of() : criteria,
                    SearchRequest.class);
            return parsed == null ? criteriaMapper.convertValue(Map.of(), SearchRequest.class) : parsed;
        } catch (RuntimeException ex) {
            throw SearchApiException.invalidParameter("criteria", "The saved-search criteria are not valid");
        }
    }

    private List<LivePlacement> liveNational() {
        try {
            return CompletableFuture.supplyAsync(() -> inventory.live(ALERT_EMAIL, null), executor)
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException ex) {
            log.debug("Live ALERT_EMAIL placements unavailable; the alert goes out unsponsored: {}", ex.toString());
            return null;
        }
    }

    private static Query exclusions(List<UUID> listingIds, UUID ownerId) {
        BoolQuery.Builder bool = new BoolQuery.Builder();
        boolean any = false;
        if (listingIds != null && !listingIds.isEmpty()) {
            bool.should(terms("id", listingIds.stream().filter(Objects::nonNull).map(UUID::toString)
                    .collect(Collectors.toSet())));
            any = true;
        }
        if (ownerId != null) {
            bool.should(term("ownerId", ownerId.toString()));
            any = true;
        }
        return any ? Query.of(q -> q.bool(bool.minimumShouldMatch("1").build())) : null;
    }

    // -- shared --------------------------------------------------------------------

    /**
     * Every surface's live placements, read in parallel, or {@code null} when
     * any of them could not be read within the timeout: a half answer would
     * let SEARCH_TOP take slots LOCALITY_TOP paid to be first in.
     */
    private Map<PromotedSurface, List<LivePlacement>> liveAll(Map<PromotedSurface, String> scopes) {
        Map<PromotedSurface, CompletableFuture<List<LivePlacement>>> calls = new LinkedHashMap<>();
        scopes.forEach((surface, scope) -> calls.put(surface,
                CompletableFuture.supplyAsync(() -> inventory.live(surface.name(), scope), executor)));
        try {
            CompletableFuture.allOf(calls.values().toArray(CompletableFuture[]::new))
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException ex) {
            log.debug("Live placements unavailable; serving no promotion: {}", ex.toString());
            calls.values().forEach(call -> call.cancel(true));
            return null;
        }
        Map<PromotedSurface, List<LivePlacement>> live = new LinkedHashMap<>();
        calls.forEach((surface, call) -> live.put(surface, call.join()));
        return live;
    }

    /**
     * The live listings that also match the page's query, by id. One query for
     * every surface on the page: a few ids at most (capacity is 3, 2 and 1).
     */
    private Map<String, PropertyDocument> eligibleDocuments(Iterable<List<LivePlacement>> live, Query matching,
            Query excluded) {
        Set<String> ids = new LinkedHashSet<>();
        live.forEach(placements -> placements.forEach(p -> ids.add(p.listingId().toString())));
        if (ids.isEmpty()) {
            return Map.of();
        }
        BoolQuery.Builder bool = new BoolQuery.Builder()
                .filter(matching)
                .filter(terms("id", ids))
                .filter(term("status", PropertyStatus.ACTIVE.name()));
        if (excluded != null) {
            bool.mustNot(excluded);
        }
        Map<String, PropertyDocument> found = new LinkedHashMap<>();
        operations.search(new NativeQueryBuilder()
                        .withQuery(Query.of(q -> q.bool(bool.build())))
                        .withMaxResults(ids.size())
                        .build(), PropertyDocument.class)
                .getSearchHits().stream()
                .map(SearchHit::getContent)
                .forEach(doc -> found.put(doc.getId(), doc));
        return found;
    }

    private static List<Candidate> candidates(PromotedSurface surface, Map<PromotedSurface, List<LivePlacement>> live,
            Map<PromotedSurface, String> scopes, Map<String, PropertyDocument> eligible,
            Predicate<PropertyDocument> inScope) {
        List<LivePlacement> placements = live.getOrDefault(surface, List.of());
        List<Candidate> out = new ArrayList<>();
        for (LivePlacement placement : placements) {
            PropertyDocument doc = eligible.get(placement.listingId().toString());
            if (doc != null && inScope.test(doc)) {
                out.add(new Candidate(surface.name(), placement.placementId(), placement.listingId(),
                        scopes.get(surface)));
            }
        }
        return out;
    }

    private List<PromotedItem> items(List<Candidate> chosen, Map<String, PropertyDocument> eligible) {
        List<PromotedItem> items = new ArrayList<>();
        for (Candidate candidate : chosen) {
            int position = items.size() + 1;
            items.add(new PromotedItem(candidate.surface(), position,
                    PromotedSurface.creativeSlot(candidate.surface(), position), candidate.placementId(),
                    tokens.sign(candidate.placementId(), candidate.surface(), candidate.listingId(),
                            candidate.scopeKey(), position, Channel.WEB),
                    PropertySummaryMapper.toSummary(eligible.get(candidate.listingId().toString()))));
        }
        return List.copyOf(items);
    }

    private static String singleLocality(List<String> localitySlugs) {
        if (localitySlugs == null) {
            return null;
        }
        Set<String> distinct = localitySlugs.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        return distinct.size() == 1 ? distinct.iterator().next() : null;
    }

    private static UUID parseId(String value) {
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException ex) {
            throw SearchApiException.invalidParameter("forListing", "forListing is not a listing id");
        }
    }

    private static Query term(String field, String value) {
        return Query.of(q -> q.term(t -> t.field(field).value(value)));
    }

    private static Query terms(String field, Set<String> values) {
        List<FieldValue> list = values.stream().map(FieldValue::of).toList();
        return Query.of(q -> q.terms(t -> t.field(field).terms(v -> v.value(list))));
    }
}
