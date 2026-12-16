package com.nivas.place;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

/**
 * Cache headers for public reference data: one hour in browsers and the CDN,
 * validated by the registry version. Returning the ETag on the
 * {@link ResponseEntity} is enough for Spring MVC to answer a matching
 * {@code If-None-Match} with 304 and no body.
 */
public final class PlaceCaching {

    /** Spelled out rather than built, so the header reads exactly as the contract does. */
    public static final String CACHE_CONTROL = "public, max-age=3600";

    private PlaceCaching() {
    }

    public static String etag(long version) {
        return "W/\"places-v" + version + "\"";
    }

    public static <T> ResponseEntity<T> ok(long version, T body) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
                .eTag(etag(version))
                .body(body);
    }
}
