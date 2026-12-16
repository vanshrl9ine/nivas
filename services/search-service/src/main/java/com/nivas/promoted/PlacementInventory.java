package com.nivas.promoted;

import java.util.List;

import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.nivas.placement.PlacementClient;
import com.nivas.placement.PlacementClient.LivePlacement;

/**
 * Live placements per (surface, scope), kept for 30 s (the Caffeine
 * {@code placements-live} cache, §A4.4). Only answers are cached: a failed
 * read throws and is retried by the next request, so serving recovers as soon
 * as monetization does. The order of a response is never cached; the caller
 * shuffles every time.
 */
@Component
public class PlacementInventory {

    public static final String CACHE_NAME = "placements-live";

    private final PlacementClient client;
    private final Cache<String, List<LivePlacement>> cache;

    public PlacementInventory(PlacementClient client, PromotedProperties properties) {
        this.client = client;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(properties.placementCacheTtl())
                // Cities and localities with a live placement: thousands at most.
                .maximumSize(20_000)
                .build();
    }

    /** The surface's live placements in slot order; throws when monetization could not be asked. */
    public List<LivePlacement> live(String surface, String scopeKey) {
        String scope = scopeKey == null ? "" : scopeKey;
        return cache.get(surface + "|" + scope, key -> client.liveWithin(surface, scope.isEmpty() ? null : scope)
                .placements());
    }

    /** For tests that change inventory and must not wait out the cache. */
    public void clear() {
        cache.invalidateAll();
    }
}
