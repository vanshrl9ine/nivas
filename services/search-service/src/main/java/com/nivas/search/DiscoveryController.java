package com.nivas.search;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.Slugs;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.config.NivasProperties;
import com.nivas.home.HomeController;
import com.nivas.places.PlacesClient;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.search.dto.SearchDtos.SuggestionResponse;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Discovery", description = "Type-ahead, trending and similar listings")
public class DiscoveryController {

    private static final String SUGGEST_BUCKET = "suggest";
    private static final int MAX_TRENDING = 12;

    private final PropertyDiscoveryService discoveryService;
    private final RateLimiter rateLimiter;
    private final NivasProperties properties;
    private final PlacesClient places;

    static final String SIMILAR_CACHE = "public, max-age=300";

    public DiscoveryController(PropertyDiscoveryService discoveryService, RateLimiter rateLimiter,
            NivasProperties properties, PlacesClient places) {
        this.discoveryService = discoveryService;
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.places = places;
    }

    /**
     * Type-ahead suggestions.
     *
     * <p>Fires on every keystroke, so it gets its own rate-limit bucket rather
     * than sharing the search one — a user typing "koramangala" would otherwise
     * burn eleven of their sixty search permits before pressing enter. The
     * allowance is generous for the same reason.
     */
    @GetMapping("/search/suggest")
    @Operation(summary = "Completion suggestions for a partial query")
    public SuggestionResponse suggest(
            @RequestParam @Size(min = 1, max = 80) String q,
            @RequestParam(required = false) String city,
            @CurrentUser AppUserPrincipal principal,
            HttpServletRequest httpRequest) {

        NivasProperties.RateLimit.Rule rule = properties.rateLimit().suggest();
        rateLimiter.consume(SUGGEST_BUCKET, RateLimitSubject.of(principal, httpRequest),
                rule.permits(), rule.window());

        return discoveryService.suggest(q, city);
    }

    /**
     * The most-viewed listings today.
     *
     * <p>Ranked by the live Redis counter, not the {@code viewCount} in the
     * index — that one is only as fresh as the last reindex.
     */
    @GetMapping("/search/trending")
    @Operation(summary = "Most-viewed listings today")
    public ResponseEntity<List<PropertySummary>> trending(
            @RequestParam(defaultValue = "6") @Min(1) @Max(MAX_TRENDING) int limit,
            @RequestParam(required = false) @Size(max = 80) String city) {
        List<PropertySummary> listings = city == null || city.isBlank()
                ? discoveryService.trending(limit)
                : discoveryService.trendingIn(places.knownCity(city).map(PlacesClient.City::slug)
                        .orElse(Slugs.slugify(city)), limit);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, HomeController.HOME_CACHE).body(listings);
    }

    /**
     * Live listings like this one, in the same city and of the same listing type
     * (F-05). Below 1, {@code size} is {@code invalid_parameter}. An unknown or no
     * longer live listing answers {@code []}.
     *
     * <p>Above 12, {@code size} is capped rather than refused (DEC-45, a contract
     * deviation awaiting the tech director's ruling; qa1's fixture expects 400).
     * This parameter is the only place that decides it: to refuse instead, add
     * {@code @Max(PropertyDiscoveryService.MAX_SIMILAR)} next to {@code @Min(1)};
     * the only test to change is {@code SearchPipelineIT.similarSizeAboveTwelveIsCapped}.
     */
    @GetMapping("/properties/{propertyId}/similar")
    @Operation(summary = "Live listings comparable to this one in the same city, by text, distance and price")
    public ResponseEntity<List<PropertySummary>> similar(@PathVariable UUID propertyId,
            @RequestParam(defaultValue = "" + PropertyDiscoveryService.DEFAULT_SIMILAR) @Min(1) int size) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, SIMILAR_CACHE)
                .body(discoveryService.similarTo(propertyId, size));
    }
}
