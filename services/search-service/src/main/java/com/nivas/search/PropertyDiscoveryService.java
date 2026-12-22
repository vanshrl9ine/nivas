package com.nivas.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregation;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.suggest.response.CompletionSuggestion;
import org.springframework.data.elasticsearch.core.suggest.response.Suggest;
import org.springframework.stereotype.Service;

import com.nivas.trending.TrendingViews;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.places.PlacesClient;
import com.nivas.search.SuggestCityScope.PlaceCounts;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.search.dto.SearchDtos.SuggestionResponse;
import com.nivas.search.dto.SearchDtos.SuggestionResponse.Suggestion;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.query_dsl.FunctionBoostMode;
import co.elastic.clients.elasticsearch._types.query_dsl.FunctionScore;
import co.elastic.clients.elasticsearch._types.query_dsl.FunctionScoreMode;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.search.CompletionContext;
import co.elastic.clients.elasticsearch.core.search.FieldSuggester;
import co.elastic.clients.elasticsearch.core.search.Suggester;

/**
 * The discovery surfaces around search: type-ahead, trending, and "more like
 * this one".
 *
 * <p>Separate from {@link PropertySearchService} because these answer a different
 * question. Search is "show me what matches these filters"; these are "help me
 * work out what to ask for". They also have quite different latency budgets — a
 * suggestion is on the critical path of a keystroke.
 */
@Service
public class PropertyDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(PropertyDiscoveryService.class);

    private static final String SUGGESTION_NAME = "listing-suggest";
    private static final int MAX_SUGGESTIONS = 8;
    /** Similar homes shown when the page does not say how many (§3.4). */
    public static final int DEFAULT_SIMILAR = 6;
    /** The most similar homes one request returns; a larger {@code size} is capped (BE2-17, DEC-45). */
    public static final int MAX_SIMILAR = 12;

    /**
     * How many of the week's most-viewed listings a trending rail is chosen
     * from. A city's rail filters the national ranking, so a small city needs
     * this to be wide; past it, a listing is not trending anywhere.
     */
    static final int TRENDING_CANDIDATES = 500;

    /** More localities than the directory will hold, so a place missing from the counts has no homes. */
    private static final int MAX_COUNTED_PLACES = 10_000;

    private final ElasticsearchOperations operations;
    private final TrendingViews viewCounter;
    private final SuggestCityScope cityScope;
    private final PlacesClient places;
    private final PlaceSuggester placeSuggester;

    public PropertyDiscoveryService(ElasticsearchOperations operations, TrendingViews viewCounter,
            SuggestCityScope cityScope, PlacesClient places, PlaceSuggester placeSuggester) {
        this.operations = operations;
        this.viewCounter = viewCounter;
        this.cityScope = cityScope;
        this.places = places;
        this.placeSuggester = placeSuggester;
    }

    // -- type-ahead ----------------------------------------------------------

    /**
     * Completion suggestions for a partial query, and the places it names.
     *
     * <p>The places come from the directory in memory, so they still answer when
     * Elasticsearch does not; only their counts are then unknown.
     *
     * @param city optional; a slug, name or alias
     */
    public SuggestionResponse suggest(String prefix, String city) {
        if (prefix == null || prefix.isBlank()) {
            return new SuggestionResponse(List.of(), List.of());
        }
        PlacesClient.City known = places.cachedKnownCity(city).orElse(null);

        List<Suggestion> suggestions = List.of();
        PlaceCounts counts = null;
        try {
            suggestions = completions(prefix, known == null ? city : known.name());
            // After the completions, so an outage costs a keystroke one failed call, not two.
            counts = cityScope.placeCounts();
        } catch (RuntimeException ex) {
            // A dropdown that fails should show less, not break the page the
            // user is typing into.
            log.warn("Suggestion lookup failed for prefix '{}'", prefix, ex);
        }
        return new SuggestionResponse(suggestions,
                placeSuggester.suggest(prefix, known == null ? null : known.slug(), counts));
    }

    /**
     * Phrasings of live listings that start with what was typed.
     *
     * <p>Uses the completion suggester rather than a prefix query on an
     * edge-ngram field. The suggester is backed by an in-memory FST built at
     * index time, so it answers in roughly constant time regardless of corpus
     * size — which is what makes it viable on every keystroke. A prefix query
     * would scan the inverted index instead.
     *
     * @param city optional; scopes suggestions using the category context in the
     *             mapping, so typing in the Pune UI does not surface Delhi
     */
    private List<Suggestion> completions(String prefix, String city) {
        Suggester suggester = Suggester.of(s -> s
                .suggesters(SUGGESTION_NAME, FieldSuggester.of(fs -> fs
                        .prefix(prefix.trim())
                        .completion(c -> {
                            c.field("suggest")
                                    .size(MAX_SUGGESTIONS)
                                    // The same phrasing is indexed for many listings
                                    // ("2 BHK in Koramangala"); without this the
                                    // dropdown is the same line eight times.
                                    .skipDuplicates(true)
                                    // One edit of tolerance. Enough for a slipped
                                    // key, tight enough that "villa" does not
                                    // suggest "ville".
                                    .fuzzy(f -> f.fuzziness("AUTO"));

                            /*
                             * Contexts are mandatory, not optional.
                             *
                             * The mapping declares a category context on this
                             * field, and Elasticsearch then *requires* one on
                             * every query — omitting it fails the shard outright
                             * rather than matching everything, which is the
                             * opposite of what "optional filter" would suggest.
                             *
                             * So an unscoped request supplies every known city
                             * instead of no context at all.
                             */
                            List<String> scope = (city == null || city.isBlank())
                                    ? knownCities()
                                    : List.of(city.trim().toLowerCase());

                            c.contexts("city", scope.stream()
                                    .map(name -> CompletionContext.of(
                                            ctx -> ctx.context(cv -> cv.category(name))))
                                    .toList());
                            return c;
                        }))));

        NativeQuery query = new NativeQueryBuilder()
                .withSuggester(suggester)
                // The suggester carries everything needed; asking for documents
                // as well would double the work for no benefit.
                .withMaxResults(0)
                .build();

        return readSuggestions(operations.search(query, PropertyDocument.class).getSuggest());
    }

    /**
     * Every city with listings, lowercased to match the keyword normaliser.
     *
     * <p>Read from a terms aggregation rather than from Postgres so it reflects
     * what is actually in the index — a locality with no live listings would
     * contribute a context that matches nothing.
     *
     * <p>Cached on a separate bean, not with {@code @Cacheable} here.
     * {@code @Cacheable} is applied by a proxy, and this is called from
     * {@link #completions} on {@code this}, so the annotation would be silently
     * ignored and every keystroke would run the aggregation.
     */
    List<String> knownCities() {
        return cityScope.lowercasedCityNames();
    }

    List<String> loadCityNames() {
        return liveCounts(Map.of("city", 100)).get("city").keySet().stream().toList();
    }

    /** Live homes in every city and locality, for {@link SuggestCityScope} to cache. */
    PlaceCounts loadPlaceCounts() {
        Map<String, Map<String, Long>> counts = liveCounts(
                Map.of("citySlug", MAX_COUNTED_PLACES, "localitySlug", MAX_COUNTED_PLACES));
        return new PlaceCounts(counts.get("citySlug"), counts.get("localitySlug"));
    }

    /** Live listings per value of each field, most first; {@code fields} maps a field to how many values. */
    private Map<String, Map<String, Long>> liveCounts(Map<String, Integer> fields) {
        NativeQueryBuilder query = new NativeQueryBuilder()
                .withQuery(Query.of(q -> q.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name()))))
                .withMaxResults(0);
        fields.forEach((field, size) -> query.withAggregation(field,
                Aggregation.of(a -> a.terms(t -> t.field(field).size(size)))));
        SearchHits<PropertyDocument> hits = operations.search(query.build(), PropertyDocument.class);

        Map<String, Map<String, Long>> counts = new HashMap<>();
        for (String field : fields.keySet()) {
            Map<String, Long> values = new LinkedHashMap<>();
            if (hits.getAggregations() instanceof ElasticsearchAggregations container
                    && container.get(field) instanceof ElasticsearchAggregation found
                    && found.aggregation().getAggregate().isSterms()) {
                found.aggregation().getAggregate().sterms().buckets().array()
                        .forEach(bucket -> values.put(bucket.key().stringValue(), bucket.docCount()));
            }
            counts.put(field, values);
        }
        return counts;
    }

    private List<Suggestion> readSuggestions(Suggest suggest) {
        if (suggest == null) {
            return List.of();
        }
        Suggest.Suggestion<? extends Suggest.Suggestion.Entry<? extends Suggest.Suggestion.Entry.Option>> suggestion =
                suggest.getSuggestion(SUGGESTION_NAME);
        if (suggestion == null) {
            return List.of();
        }

        // LinkedHashSet: skipDuplicates works per shard, so identical text can
        // still arrive twice from different shards. Insertion order preserves
        // Elasticsearch's ranking.
        Set<String> seen = new LinkedHashSet<>();
        List<Suggestion> results = new ArrayList<>();

        suggestion.getEntries().forEach(entry -> entry.getOptions().forEach(option -> {
            if (!seen.add(option.getText())) {
                return;
            }
            String propertyId = null;
            String suggestionCity = null;

            if (option instanceof CompletionSuggestion.Entry.Option<?> completion) {
                SearchHit<?> hit = completion.getSearchHit();
                if (hit != null && hit.getContent() instanceof PropertyDocument document) {
                    propertyId = document.getId();
                    suggestionCity = document.getCity();
                }
            }
            results.add(new Suggestion(option.getText(), propertyId, suggestionCity));
        }));

        return results;
    }

    // -- trending ------------------------------------------------------------

    /**
     * The most-viewed listings today.
     *
     * <p>Ranking comes from the Redis sorted set rather than from the
     * {@code viewCount} field in the index, because that field is only refreshed
     * when a listing is reindexed. Redis has the live number; Elasticsearch has
     * the listing content. This reads the ranking from one and hydrates from the
     * other.
     */
    public List<PropertySummary> trending(int limit) {
        return hydrate(viewCounter.trendingToday(limit));
    }

    /**
     * The home pages' trending rail (BE2-25, F-23): live listings with at
     * least {@code minViews} views over the last seven days, most viewed
     * first, in one city or (null) anywhere. The caller decides whether there
     * are enough of them to show.
     */
    public List<PropertySummary> trendingThisWeek(String citySlug, long minViews, int limit) {
        List<TrendingViews.TrendingEntry> qualifying = viewCounter.trendingThisWeek(TRENDING_CANDIDATES).stream()
                .filter(entry -> entry.views() >= minViews)
                .toList();
        return hydrate(qualifying).stream()
                .filter(summary -> citySlug == null || citySlug.equals(summary.citySlug()))
                .limit(limit)
                .toList();
    }

    /** Listings in the ranking's order; the ones no longer live are dropped. */
    private List<PropertySummary> hydrate(List<TrendingViews.TrendingEntry> ranked) {
        if (ranked.isEmpty()) {
            return List.of();
        }

        List<String> ids = ranked.stream()
                .map(entry -> entry.propertyId().toString())
                .toList();

        Query byIds = Query.of(q -> q.bool(b -> b
                .filter(f -> f.terms(t -> t.field("id")
                        .terms(tv -> tv.value(ids.stream().map(FieldValue::of).toList()))))
                // A listing can be popular and then taken down; trending must not
                // resurrect it.
                .filter(f -> f.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())))));

        SearchHits<PropertyDocument> hits = operations.search(
                new NativeQueryBuilder().withQuery(byIds).withMaxResults(ids.size()).build(),
                PropertyDocument.class);

        Map<String, PropertyDocument> byId = hits.getSearchHits().stream()
                .map(SearchHit::getContent)
                .collect(Collectors.toMap(PropertyDocument::getId, document -> document, (a, b) -> a));

        // Re-ordered to match Redis, since a terms query returns in index order.
        return ids.stream()
                .map(byId::get)
                .filter(java.util.Objects::nonNull)
                .map(PropertySummaryMapper::toSummary)
                .toList();
    }

    /**
     * Trending, narrowed to one city (canonical slug). The Redis counter is
     * national, so a wider ranking is read and filtered rather than recomputed.
     */
    public List<PropertySummary> trendingIn(String citySlug, int limit) {
        if (citySlug == null || citySlug.isBlank()) {
            return trending(limit);
        }
        return trending(Math.min(limit * 3, 50)).stream()
                .filter(summary -> citySlug.equals(summary.citySlug()))
                .limit(limit)
                .toList();
    }

    // -- similar listings ----------------------------------------------------

    /**
     * Listings a viewer of this one would plausibly also consider.
     *
     * <p>Similarity here is not only textual. {@code more_like_this} finds
     * listings described in comparable terms, and that is then reweighted by two
     * things a mover actually cares about: how close it is, and whether it is in
     * the same budget. A beautifully-worded match forty kilometres away is not a
     * useful suggestion.
     *
     * <p>Hard filters keep it honest (F-05, BE2-17): only live listings, in the
     * same city, of the same listing type, and never the listing being viewed.
     * A listing that is unknown or no longer live has no similar homes.
     *
     * @param size how many at most; capped at {@link #MAX_SIMILAR}
     */
    public List<PropertySummary> similarTo(UUID propertyId, int size) {
        PropertyDocument source = operations.get(propertyId.toString(), PropertyDocument.class);
        if (source == null || !PropertyStatus.ACTIVE.name().equals(source.getStatus())
                || source.getListingType() == null) {
            return List.of();
        }
        // The slug is what every city filter keys on; a document indexed before
        // mapping v2 only has the display name, which is canonical too (BE2-01).
        boolean bySlug = source.getCitySlug() != null && !source.getCitySlug().isBlank();
        String cityField = bySlug ? "citySlug" : "city";
        String cityValue = bySlug ? source.getCitySlug() : source.getCity();
        if (cityValue == null || cityValue.isBlank()) {
            return List.of();
        }
        int limit = Math.clamp(size, 1, MAX_SIMILAR);

        Query moreLikeThis = Query.of(q -> q.moreLikeThis(m -> m
                .fields("title", "description", "localityName.text")
                .like(l -> l.document(d -> d.index(PropertyDocument.INDEX_NAME).id(source.getId())))
                // Defaults of 2/5 are tuned for large corpora of long documents.
                // Listing descriptions are short, so a term appearing once in a
                // handful of listings is still a signal.
                .minTermFreq(1)
                .minDocFreq(1)
                .maxQueryTerms(25)
                .minimumShouldMatch("20%")));

        List<FunctionScore> proximity = new ArrayList<>();

        if (source.getLocation() != null) {
            // Halves the score by ~5km out. Decays rather than filters, so a
            // strong match slightly further away can still surface.
            proximity.add(FunctionScore.of(fn -> fn.gauss(g -> g.geo(geo -> geo
                    .field("location")
                    .placement(p -> p
                            .origin(co.elastic.clients.elasticsearch._types.GeoLocation.of(
                                    loc -> loc.latlon(ll -> ll
                                            .lat(source.getLocation().getLat())
                                            .lon(source.getLocation().getLon()))))
                            .scale("5km")
                            .offset("1km")
                            .decay(0.5))))));
        }

        if (source.getPrice() != null) {
            double price = source.getPrice().doubleValue();
            // Scaled to the source price rather than a fixed rupee amount: 20%
            // means the same thing to someone looking at 30k rent and 3 crore.
            proximity.add(FunctionScore.of(fn -> fn.gauss(g -> g.numeric(n -> n
                    .field("price")
                    .placement(p -> p
                            .origin(price)
                            .scale(Math.max(price * 0.25, 1))
                            .offset(price * 0.10)
                            .decay(0.5))))));
        }

        Query scored = proximity.isEmpty()
                ? moreLikeThis
                : Query.of(q -> q.functionScore(fs -> fs
                        .query(moreLikeThis)
                        .functions(proximity)
                        .scoreMode(FunctionScoreMode.Multiply)
                        .boostMode(FunctionBoostMode.Multiply)));

        Query withGuards = Query.of(q -> q.bool(b -> b
                .must(scored)
                .filter(f -> f.term(t -> t.field("status").value(PropertyStatus.ACTIVE.name())))
                .filter(f -> f.term(t -> t.field("listingType").value(source.getListingType())))
                .filter(f -> f.term(t -> t.field(cityField).value(cityValue)))
                // Excluding the source is not optional: it is by definition its
                // own best match and would always rank first.
                .mustNot(f -> f.term(t -> t.field("id").value(source.getId())))));

        SearchHits<PropertyDocument> hits = operations.search(
                new NativeQueryBuilder()
                        .withQuery(withGuards)
                        .withPageable(PageRequest.of(0, limit))
                        .build(),
                PropertyDocument.class);

        return hits.getSearchHits().stream()
                .map(SearchHit::getContent)
                .map(PropertySummaryMapper::toSummary)
                .toList();
    }
}
