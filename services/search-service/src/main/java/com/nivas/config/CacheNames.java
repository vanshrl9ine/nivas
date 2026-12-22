package com.nivas.config;

/**
 * Cache names, centralised so a typo in an {@code @Cacheable} annotation cannot
 * silently create an unconfigured cache with the default TTL.
 */
public final class CacheNames {

    /** Whole search responses, keyed by the normalised criteria. Very short TTL. */
    public static final String SEARCH_RESULTS = "search-results";

    /** Reference data derived from the index (e.g. the suggest city scope). */
    public static final String LOCALITIES = "localities";

    /** Live homes per city and locality, shown beside type-ahead places. */
    public static final String PLACE_COUNTS = "place-counts";

    private CacheNames() {
    }
}
