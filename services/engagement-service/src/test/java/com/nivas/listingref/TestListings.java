package com.nivas.listingref;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.searchclient.SearchDtos.SearchRequest;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds snapshots and search criteria from just the fields a test cares about.
 *
 * <p>Both records have dozens of components; building them positionally in
 * every test would bury what the test is about, and binding from a map is also
 * how they arrive in production (JSON on the wire, JSON in the criteria column).
 */
public final class TestListings {

    private static final JsonMapper JSON = JsonMapper.builder()
            // Production snapshots carry every field; test maps name only the
            // ones under test, so absent primitives take their defaults.
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private TestListings() {
    }

    /** An ACTIVE, 2 BHK, semi-furnished Bengaluru apartment for rent at 30,000, published now. */
    public static Map<String, Object> listing(UUID id) {
        Map<String, Object> fields = new HashMap<>();
        fields.put("id", id.toString());
        fields.put("version", 1);
        fields.put("status", "ACTIVE");
        fields.put("title", "2 BHK in Koramangala");
        fields.put("listingType", "RENT");
        fields.put("propertyType", "APARTMENT");
        fields.put("furnishing", "SEMI_FURNISHED");
        fields.put("bedrooms", 2);
        fields.put("bathrooms", 2);
        fields.put("carpetAreaSqft", 1100);
        fields.put("price", 30000);
        fields.put("localityId", UUID.nameUUIDFromBytes("koramangala".getBytes()).toString());
        fields.put("localitySlug", "koramangala-bengaluru");
        fields.put("localityName", "Koramangala");
        fields.put("city", "Bengaluru");
        fields.put("imageCount", 6);
        fields.put("publishedAt", Instant.now().toString());
        return fields;
    }

    public static ListingSnapshot snapshot(Map<String, Object> fields) {
        return JSON.convertValue(fields, ListingSnapshot.class);
    }

    public static ListingRef ref(Map<String, Object> fields) {
        ListingSnapshot snapshot = snapshot(fields);
        ListingRef ref = new ListingRef(snapshot.id());
        ref.apply(snapshot, Instant.now());
        return ref;
    }

    public static SearchRequest criteria(Map<String, Object> fields) {
        return JSON.convertValue(fields, SearchRequest.class);
    }

    public static Map<String, Object> with(Map<String, Object> base, Object... keyValues) {
        Map<String, Object> copy = new HashMap<>(base);
        for (int i = 0; i < keyValues.length; i += 2) {
            copy.put((String) keyValues[i], keyValues[i + 1]);
        }
        return copy;
    }
}
