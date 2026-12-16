package com.nivas.map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.config.NivasProperties;
import com.nivas.map.MapDtos.MapResponse;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * {@code GET /api/v1/search/map} (BE2-27): the search parameters plus {@code
 * bbox} and {@code zoom}. Public and the same for everyone, so cacheable for a
 * minute; it shares the search rate limit.
 */
@RestController
@Validated
@RequestMapping("/api/v1/search")
@Tag(name = "Search", description = "Faceted, geo-aware listing search")
public class MapController {

    static final String MAP_CACHE = "public, max-age=60";
    private static final String RATE_LIMIT_BUCKET = "search";

    private final MapService maps;
    private final RateLimiter rateLimiter;
    private final NivasProperties properties;

    public MapController(MapService maps, RateLimiter rateLimiter, NivasProperties properties) {
        this.maps = maps;
        this.rateLimiter = rateLimiter;
        this.properties = properties;
    }

    @GetMapping("/map")
    @Operation(summary = "Listings in the map's box: clusters above 200 or below zoom 13, else pins")
    public ResponseEntity<MapResponse> map(@Valid SearchRequest request,
            @RequestParam(required = false) String bbox,
            @RequestParam @Min(0) @Max(22) int zoom,
            @CurrentUser AppUserPrincipal principal, HttpServletRequest httpRequest) {
        NivasProperties.RateLimit.Rule rule = properties.rateLimit().search();
        rateLimiter.consume(RATE_LIMIT_BUCKET, RateLimitSubject.of(principal, httpRequest), rule.permits(),
                rule.window());
        request.requireCompleteGeo();
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, MAP_CACHE).body(maps.map(request, bbox, zoom));
    }
}
