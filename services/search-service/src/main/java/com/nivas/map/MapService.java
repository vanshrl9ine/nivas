package com.nivas.map;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.data.elasticsearch.client.elc.ElasticsearchAggregations;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.stereotype.Service;

import com.nivas.map.MapDtos.Cluster;
import com.nivas.map.MapDtos.MapResponse;
import com.nivas.map.MapDtos.Pin;
import com.nivas.search.PropertyQueryBuilder;
import com.nivas.search.PropertySearchService;
import com.nivas.search.PropertySummaryMapper;
import com.nivas.search.SearchRequestBuilder;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.web.SearchApiException;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.aggregations.GeoTileGridBucket;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;

/**
 * Map search (BE2-27, F-37, §3.12): the listings in the visible box, as
 * clusters when there are many or the map is zoomed out, else as pins.
 *
 * <p>Every search filter applies, a drawn polygon included. Pins carry only
 * what a map marker shows, at the public projection. Cluster centres are the
 * mean of their listings' indexed points, rounded to 3 decimal places, or to 2
 * when any listing in the cluster has a private address: a cluster of one
 * private home must not be finer than its own pin would be.
 */
@Service
public class MapService {

    /** Above this many listings in view, clusters only. */
    public static final int MAX_PINS = 200;
    /** Below this zoom, clusters only. */
    public static final int PIN_ZOOM = 13;
    static final int MAX_CLUSTERS = 1000;
    private static final String CLUSTERS = "clusters";

    private final ElasticsearchOperations operations;
    private final PropertyQueryBuilder queryBuilder;
    private final PropertySearchService searchService;

    public MapService(ElasticsearchOperations operations, PropertyQueryBuilder queryBuilder,
            PropertySearchService searchService) {
        this.operations = operations;
        this.queryBuilder = queryBuilder;
        this.searchService = searchService;
    }

    /**
     * @param bbox {@code minLon,minLat,maxLon,maxLat}
     * @param zoom the map's zoom level, 0–22
     */
    public MapResponse map(SearchRequest original, String bbox, int zoom) {
        double[] box = parseBox(bbox);
        SearchRequest request = searchService.withCanonicalCity(SearchRequestBuilder.from(original)
                .boundingBox(box[3], box[0], box[1], box[2]).build());
        request.requireValidGeo();
        request.requireConsistentRanges();

        boolean pinsPossible = zoom >= PIN_ZOOM;
        NativeQueryBuilder builder = new NativeQueryBuilder()
                .withQuery(queryBuilder.build(request))
                .withTrackTotalHits(true)
                .withMaxResults(pinsPossible ? MAX_PINS : 0)
                .withAggregation(CLUSTERS, clusters(zoom));
        SearchHits<PropertyDocument> hits = operations.search(builder.build(), PropertyDocument.class);
        long total = hits.getTotalHits();

        if (pinsPossible && total <= MAX_PINS) {
            List<Pin> pins = hits.getSearchHits().stream()
                    .map(SearchHit::getContent)
                    .map(PropertySummaryMapper::toSummary)
                    .map(MapService::pin)
                    .toList();
            return new MapResponse(total, null, pins);
        }
        return new MapResponse(total, readClusters(hits), null);
    }

    static Pin pin(PropertySummary s) {
        return new Pin(s.id(), s.ref(), s.slug(), s.latitude(), s.longitude(), s.price(), s.bedrooms(),
                s.listingType());
    }

    /** Grid cells about a quarter of a map tile across at this zoom. */
    static int precision(int zoom) {
        return Math.clamp(zoom + 2, 0, 29);
    }

    private static Aggregation clusters(int zoom) {
        Query privateAddress = Query.of(q -> q.term(t -> t.field("addressVisibility")
                .value(FieldValue.of("PRIVATE"))));
        return Aggregation.of(a -> a
                .geotileGrid(g -> g.field("location").precision(precision(zoom)).size(MAX_CLUSTERS))
                .aggregations("centre", c -> c.geoCentroid(gc -> gc.field("location")))
                .aggregations("private", p -> p.filter(privateAddress)));
    }

    private static List<Cluster> readClusters(SearchHits<PropertyDocument> hits) {
        List<Cluster> clusters = new ArrayList<>();
        if (!(hits.getAggregations() instanceof ElasticsearchAggregations container)) {
            return clusters;
        }
        var grid = container.get(CLUSTERS);
        if (grid == null) {
            return clusters;
        }
        Aggregate aggregate = grid.aggregation().getAggregate();
        if (!aggregate.isGeotileGrid()) {
            return clusters;
        }
        for (GeoTileGridBucket bucket : aggregate.geotileGrid().buckets().array()) {
            Aggregate centre = bucket.aggregations().get("centre");
            if (centre == null || !centre.isGeoCentroid() || centre.geoCentroid().location() == null) {
                continue;
            }
            var location = centre.geoCentroid().location();
            if (!location.isLatlon()) {
                continue;
            }
            Aggregate privateCount = bucket.aggregations().get("private");
            int scale = privateCount != null && privateCount.isFilter() && privateCount.filter().docCount() > 0
                    ? 2 : 3;
            clusters.add(new Cluster(round(location.latlon().lat(), scale), round(location.latlon().lon(), scale),
                    bucket.docCount()));
        }
        clusters.sort(Comparator.comparingLong(Cluster::count).reversed());
        return clusters;
    }

    static double round(double value, int scale) {
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }

    /** {@code minLon,minLat,maxLon,maxLat}; 400 when missing or malformed. */
    static double[] parseBox(String bbox) {
        if (bbox == null || bbox.isBlank()) {
            throw SearchApiException.invalidParameter("bbox is required: minLon,minLat,maxLon,maxLat");
        }
        String[] parts = bbox.split(",");
        if (parts.length != 4) {
            throw SearchApiException.invalidParameter("bbox must be minLon,minLat,maxLon,maxLat");
        }
        double[] box = new double[4];
        try {
            for (int i = 0; i < 4; i++) {
                box[i] = Double.parseDouble(parts[i].trim());
            }
        } catch (NumberFormatException e) {
            throw SearchApiException.invalidParameter("bbox must be minLon,minLat,maxLon,maxLat");
        }
        if (!(box[1] <= box[3])) {
            throw SearchApiException.invalidParameter("bbox minLat must not be above maxLat");
        }
        return box;
    }
}
