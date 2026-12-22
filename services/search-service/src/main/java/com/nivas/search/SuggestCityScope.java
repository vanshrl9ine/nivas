package com.nivas.search;

import java.util.List;
import java.util.Map;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import com.nivas.config.CacheNames;

/**
 * Caches what the type-ahead reads from the index besides the completions: the
 * cities it scopes over and the live homes in each place.
 *
 * <p>A whole bean for two cached values looks like overkill, and is not.
 * {@code @Cacheable} is applied by a proxy, so annotating the methods on
 * {@link PropertyDiscoveryService} and calling it from that same class would
 * bypass the cache entirely — the aggregations would then run on every keystroke,
 * which is the one place it must not.
 */
@Component
class SuggestCityScope {

    private final PropertyDiscoveryService discoveryService;

    /**
     * Lazy because the dependency is circular: discovery needs the cached scope,
     * and the scope needs discovery to compute it. A lazy proxy breaks the cycle
     * without either class knowing about it.
     */
    SuggestCityScope(@Lazy PropertyDiscoveryService discoveryService) {
        this.discoveryService = discoveryService;
    }

    @Cacheable(cacheNames = CacheNames.LOCALITIES, key = "'suggest-city-scope'")
    public List<String> lowercasedCityNames() {
        return discoveryService.loadCityNames();
    }

    @Cacheable(cacheNames = CacheNames.PLACE_COUNTS, key = "'suggest-place-counts'")
    public PlaceCounts placeCounts() {
        return discoveryService.loadPlaceCounts();
    }

    /** Live homes by city slug and by global locality slug; a place missing here has none. */
    public record PlaceCounts(Map<String, Long> cities, Map<String, Long> localities) {
    }
}
