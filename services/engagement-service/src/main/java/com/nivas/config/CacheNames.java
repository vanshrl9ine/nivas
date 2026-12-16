package com.nivas.config;

/** Cache names, with TTLs under {@code nivas.cache.ttls}. */
public final class CacheNames {

    /** Locality lookups from listing-service, by slug. */
    public static final String LOCALITY_REFS = "locality-refs";

    private CacheNames() {
    }
}
