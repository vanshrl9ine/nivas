package com.nivas.stats;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregation;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.SellerType;
import com.nivas.places.PlacesClient;
import com.nivas.places.PlacesClient.CityLookup;
import com.nivas.places.PlacesClient.Locality;
import com.nivas.search.PropertyQueryBuilder;
import com.nivas.search.document.PropertyDocument;
import com.nivas.stats.StatsDtos.BhkMedian;
import com.nivas.stats.StatsDtos.ByListingType;
import com.nivas.stats.StatsDtos.NearbyLocality;
import com.nivas.stats.StatsDtos.PlaceStats;
import com.nivas.stats.StatsDtos.PriceStats;
import com.nivas.stats.StatsDtos.SalePrice;
import com.nivas.stats.StatsDtos.TypeCount;
import com.nivas.web.SearchApiException;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.AggregationRange;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.aggregations.RangeBucket;
import co.elastic.clients.elasticsearch._types.aggregations.StatsAggregate;
import co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;

/**
 * Live-listing statistics for a city or locality (F-20) and the price reference
 * for the publish-time outlier check (F-26), all from one aggregation query
 * against the index each.
 *
 * <p>The thresholds live here, not in the web: a BHK row appears only with at
 * least {@value #MIN_LISTINGS} live listings, and so does the sale price range,
 * so a page can never print a "median" of one home (which would also be that
 * owner's asking price, published as a market figure).
 */
@Service
public class PlaceStatsService {

    /** The fewest live listings behind any published median or range. */
    public static final int MIN_LISTINGS = 3;
    /** Nearby localities a page asks for when it does not say. */
    public static final int DEFAULT_NEARBY = 6;
    public static final int MAX_NEARBY = 20;

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    /** "4 BHK" means 4 or more, as on {@code /search}. */
    private static final int BEDROOM_CAP = 4;

    private final ElasticsearchOperations operations;
    private final PropertyQueryBuilder queryBuilder;
    private final PlacesClient places;
    private final Clock clock;

    public PlaceStatsService(ElasticsearchOperations operations, PropertyQueryBuilder queryBuilder,
            PlacesClient places, Clock clock) {
        this.operations = operations;
        this.queryBuilder = queryBuilder;
        this.places = places;
        this.clock = clock;
    }

    /** A city and, optionally, one of its localities, resolved against the places directory. */
    public record Place(String citySlug, String localitySlug, boolean unchecked) {
    }

    /**
     * Resolves the place a stats request names. The city may be a slug, a name or
     * an alias; the locality its global slug or its URL slug within that city.
     * Anything the loaded directory does not know is {@code 404 place_not_found}.
     * Before the directory has ever loaded, the place is taken as given and the
     * answer is marked unchecked (cached only briefly).
     */
    public Place resolve(String city, String locality) {
        if (city == null || city.isBlank()) {
            throw SearchApiException.invalidParameter("citySlug", "citySlug is required");
        }
        CityLookup lookup = places.resolveCity(city);
        if (lookup.status() == CityLookup.Status.NOT_FOUND) {
            throw SearchApiException.placeNotFound(city.trim());
        }
        String citySlug = lookup.city().slug();
        boolean unchecked = lookup.status() == CityLookup.Status.UNAVAILABLE;
        if (locality == null || locality.isBlank()) {
            return new Place(citySlug, null, unchecked);
        }
        if (unchecked) {
            return new Place(citySlug, places.canonicalLocality(citySlug, locality), true);
        }
        Locality known = places.locality(citySlug, locality)
                .orElseThrow(() -> SearchApiException.placeNotFound(locality.trim()));
        return new Place(citySlug, known.slug(), false);
    }

    // -- GET /api/v1/search/stats ------------------------------------------------

    public PlaceStats stats(Place place) {
        Map<String, Aggregation> aggregations = new HashMap<>();
        aggregations.put("live", terms("listingType", 10));
        aggregations.put("types", terms("propertyType", 20));
        aggregations.put("owners", Aggregation.of(a -> a
                .filter(term("sellerType", SellerType.OWNER.name()))
                .aggregations("byType", terms("listingType", 10))));
        aggregations.put("rent", Aggregation.of(a -> a
                .filter(term("listingType", ListingType.RENT.name()))
                .aggregations("bhk", Aggregation.of(b -> b
                        .range(r -> r.field("bedrooms").ranges(bedroomRanges()))
                        .aggregations("median", median())))));
        aggregations.put("sale", Aggregation.of(a -> a
                .filter(term("listingType", ListingType.SALE.name()))
                .aggregations("price", Aggregation.of(s -> s.stats(st -> st.field("price"))))));

        Map<String, Aggregate> result = aggregate(placeFilter(place.citySlug(), place.localitySlug()), aggregations);

        Map<String, Long> live = termCounts(result.get("live"));
        Map<String, Long> owners = termCounts(subAggregate(result.get("owners"), "byType"));

        List<BhkMedian> bhk = new ArrayList<>();
        Aggregate bhkRanges = subAggregate(result.get("rent"), "bhk");
        if (bhkRanges != null && bhkRanges.isRange()) {
            for (RangeBucket bucket : bhkRanges.range().buckets().array()) {
                BigDecimal median = percentile(bucket.aggregations().get("median"), "50.0");
                if (bucket.docCount() >= MIN_LISTINGS && bucket.from() != null && median != null) {
                    bhk.add(new BhkMedian(bucket.from().intValue(), median, bucket.docCount()));
                }
            }
        }

        SalePrice salePrice = null;
        Aggregate sale = subAggregate(result.get("sale"), "price");
        if (sale != null && sale.isStats() && sale.stats().count() >= MIN_LISTINGS) {
            StatsAggregate stats = sale.stats();
            salePrice = new SalePrice(rupees(stats.min()), rupees(stats.max()), stats.count());
        }

        List<TypeCount> typeMix = new ArrayList<>();
        termCounts(result.get("types")).forEach((type, count) -> typeMix.add(new TypeCount(type, count)));
        typeMix.sort(Comparator.comparingLong(TypeCount::count).reversed().thenComparing(TypeCount::propertyType));

        return new PlaceStats(LocalDate.now(clock.withZone(INDIA)),
                new ByListingType(live.getOrDefault("RENT", 0L), live.getOrDefault("SALE", 0L)),
                bhk, salePrice, typeMix,
                new ByListingType(owners.getOrDefault("RENT", 0L), owners.getOrDefault("SALE", 0L)));
    }

    // -- GET /api/v1/search/nearby-localities ------------------------------------

    /**
     * The localities of the same city closest to this one, by the distance
     * between the centroids in the places directory. Localities without a
     * centroid cannot be placed and are left out; so is everything when this
     * locality has none.
     */
    public List<NearbyLocality> nearby(String localitySlug, int size) {
        if (localitySlug == null || localitySlug.isBlank()) {
            throw SearchApiException.invalidParameter("localitySlug", "localitySlug is required");
        }
        Locality origin = places.locality(null, localitySlug)
                .orElseThrow(() -> SearchApiException.placeNotFound(localitySlug.trim()));
        if (origin.latitude() == null || origin.longitude() == null) {
            return List.of();
        }
        int limit = Math.clamp(size, 1, MAX_NEARBY);
        List<Candidate> closest = nearest(origin, limit);
        if (closest.isEmpty()) {
            return List.of();
        }

        List<FieldValue> slugs = closest.stream().map(c -> FieldValue.of(c.locality().slug())).toList();
        Query filter = Query.of(q -> q.bool(b -> b
                .filter(term("status", PropertyStatus.ACTIVE.name()))
                .filter(f -> f.terms(t -> t.field("localitySlug").terms(tv -> tv.value(slugs))))));
        Map<String, Aggregate> result = aggregate(filter, Map.of("localities", Aggregation.of(a -> a
                .terms(t -> t.field("localitySlug").size(slugs.size()))
                .aggregations("rent2", Aggregation.of(r -> r
                        .filter(f -> f.bool(b -> b
                                .filter(term("listingType", ListingType.RENT.name()))
                                .filter(term("bedrooms", "2"))))
                        .aggregations("median", median()))))));

        Map<String, StringTermsBucket> byLocality = new HashMap<>();
        Aggregate localities = result.get("localities");
        if (localities != null && localities.isSterms()) {
            localities.sterms().buckets().array().forEach(b -> byLocality.put(b.key().stringValue(), b));
        }

        List<NearbyLocality> rows = new ArrayList<>();
        for (Candidate candidate : closest) {
            Locality l = candidate.locality();
            StringTermsBucket bucket = byLocality.get(l.slug());
            long live = bucket == null ? 0 : bucket.docCount();
            BigDecimal medianRent2Bhk = null;
            Aggregate rent2 = bucket == null ? null : bucket.aggregations().get("rent2");
            if (rent2 != null && rent2.isFilter() && rent2.filter().docCount() >= MIN_LISTINGS) {
                medianRent2Bhk = percentile(rent2.filter().aggregations().get("median"), "50.0");
            }
            rows.add(new NearbyLocality(l.slug(), l.urlSlug(), l.name(),
                    BigDecimal.valueOf(candidate.km()).setScale(1, RoundingMode.HALF_UP).doubleValue(), live,
                    medianRent2Bhk));
        }
        return rows;
    }

    /** A locality of the same city as some origin, and how far apart their centroids are. */
    public record Candidate(Locality locality, double km) {
    }

    /**
     * The localities of the origin's city nearest to it by centroid, closest
     * first, without the origin; empty when the origin has no centroid.
     */
    public List<Candidate> nearest(Locality origin, int limit) {
        if (origin.latitude() == null || origin.longitude() == null) {
            return List.of();
        }
        return places.localitiesOf(origin.citySlug()).stream()
                .filter(l -> !l.slug().equals(origin.slug()) && l.latitude() != null && l.longitude() != null)
                .map(l -> new Candidate(l, distanceKm(origin.latitude(), origin.longitude(), l.latitude(),
                        l.longitude())))
                .sorted(Comparator.comparingDouble(Candidate::km).thenComparing(c -> c.locality().slug()))
                .limit(limit)
                .toList();
    }

    // -- GET /internal/search/price-stats ----------------------------------------

    /**
     * The asking prices of comparable live homes: same city, locality when
     * given, listing type, property type and bedrooms when given. Nulls when
     * none match; the caller decides how many is enough.
     */
    public PriceStats priceStats(String citySlug, String localitySlug, ListingType listingType,
            String propertyType, Short bedrooms) {
        List<Query> filters = new ArrayList<>();
        filters.add(placeFilter(citySlug, localitySlug));
        filters.add(term("listingType", listingType.name()));
        if (propertyType != null && !propertyType.isBlank()) {
            filters.add(term("propertyType", propertyType.trim().toUpperCase(java.util.Locale.ROOT)));
        }
        if (bedrooms != null) {
            filters.add(bedrooms >= BEDROOM_CAP
                    ? Query.of(q -> q.range(r -> r.number(n -> n.field("bedrooms").gte((double) BEDROOM_CAP))))
                    : term("bedrooms", String.valueOf(bedrooms)));
        }
        Query filter = Query.of(q -> q.bool(b -> b.filter(filters)));
        Map<String, Aggregate> result = aggregate(filter, Map.of(
                "count", Aggregation.of(a -> a.valueCount(v -> v.field("price"))),
                "percentiles", Aggregation.of(a -> a.percentiles(p -> p.field("price").percents(10.0, 50.0, 90.0)))));
        Aggregate count = result.get("count");
        long n = count != null && count.isValueCount() && count.valueCount().value() != null
                ? count.valueCount().value().longValue() : 0;
        Aggregate percentiles = result.get("percentiles");
        if (n == 0) {
            return new PriceStats(0, null, null, null);
        }
        return new PriceStats(n, percentile(percentiles, "50.0"), percentile(percentiles, "10.0"),
                percentile(percentiles, "90.0"));
    }

    // -- helpers -------------------------------------------------------------------

    /** Live listings in this city (slug, or the display name of an older document) and locality. */
    private Query placeFilter(String citySlug, String localitySlug) {
        return Query.of(q -> q.bool(b -> {
            b.filter(term("status", PropertyStatus.ACTIVE.name()));
            b.filter(queryBuilder.cityFilter(citySlug));
            if (localitySlug != null && !localitySlug.isBlank()) {
                b.filter(term("localitySlug", localitySlug));
            }
            return b;
        }));
    }

    private Map<String, Aggregate> aggregate(Query filter, Map<String, Aggregation> aggregations) {
        NativeQueryBuilder builder = new NativeQueryBuilder().withQuery(filter).withMaxResults(0)
                .withTrackTotalHits(true);
        aggregations.forEach(builder::withAggregation);
        SearchHits<PropertyDocument> hits = operations.search(builder.build(), PropertyDocument.class);
        Map<String, Aggregate> byName = new HashMap<>();
        if (hits.hasAggregations() && hits.getAggregations() instanceof ElasticsearchAggregations container) {
            for (Map.Entry<String, ElasticsearchAggregation> entry : container.aggregationsAsMap().entrySet()) {
                byName.put(entry.getKey(), entry.getValue().aggregation().getAggregate());
            }
        }
        return byName;
    }

    private static List<AggregationRange> bedroomRanges() {
        List<AggregationRange> ranges = new ArrayList<>();
        for (int bedrooms = 0; bedrooms < BEDROOM_CAP; bedrooms++) {
            double from = bedrooms;
            ranges.add(AggregationRange.of(r -> r.from(from).to(from + 1)));
        }
        ranges.add(AggregationRange.of(r -> r.from((double) BEDROOM_CAP)));
        return ranges;
    }

    private static Aggregation median() {
        return Aggregation.of(a -> a.percentiles(p -> p.field("price").percents(50.0)));
    }

    private static Aggregation terms(String field, int size) {
        return Aggregation.of(a -> a.terms(t -> t.field(field).size(size)));
    }

    private static Query term(String field, String value) {
        return Query.of(q -> q.term(t -> t.field(field).value(value)));
    }

    private static Aggregate subAggregate(Aggregate filterAggregate, String name) {
        if (filterAggregate == null || !filterAggregate.isFilter()) {
            return null;
        }
        return filterAggregate.filter().aggregations().get(name);
    }

    private static Map<String, Long> termCounts(Aggregate aggregate) {
        Map<String, Long> counts = new java.util.LinkedHashMap<>();
        if (aggregate != null && aggregate.isSterms()) {
            aggregate.sterms().buckets().array().forEach(b -> counts.put(b.key().stringValue(), b.docCount()));
        }
        return counts;
    }

    /** A percentile in whole rupees, or null when there was nothing to measure. */
    static BigDecimal percentile(Aggregate aggregate, String key) {
        if (aggregate == null || !aggregate.isTdigestPercentiles()) {
            return null;
        }
        var values = aggregate.tdigestPercentiles().values();
        Double value = null;
        if (values.isKeyed()) {
            String raw = values.keyed().get(key);
            try {
                value = raw == null ? null : Double.valueOf(raw);
            } catch (NumberFormatException e) {
                value = null;
            }
        } else {
            double wanted = Double.parseDouble(key);
            value = values.array().stream().filter(p -> p.key() == wanted)
                    .map(p -> p.value()).findFirst().orElse(null);
        }
        return value == null || value.isNaN() || value.isInfinite() ? null : rupees(value);
    }

    private static BigDecimal rupees(Double value) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(0, RoundingMode.HALF_UP);
    }

    /** Great-circle distance between two points, in kilometres. */
    static double distanceKm(double lat1, double lon1, double lat2, double lon2) {
        double earthRadiusKm = 6371.0088;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * earthRadiusKm * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
