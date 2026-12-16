package com.nivas.relax;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.config.NivasProperties;
import com.nivas.relax.RelaxationDtos.Relaxations;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/**
 * Few-or-no-results help (F-18). Takes exactly the {@code /search} parameters,
 * so the web passes its search URL's query string through unchanged. Costs up
 * to six counts, so it shares the search rate limit.
 */
@RestController
@RequestMapping("/api/v1/search")
@Tag(name = "Search", description = "Faceted, geo-aware listing search")
public class RelaxationController {

    static final String RELAXATIONS_CACHE = "public, max-age=60";
    private static final String RATE_LIMIT_BUCKET = "search";

    private final RelaxationService relaxations;
    private final RateLimiter rateLimiter;
    private final NivasProperties properties;

    public RelaxationController(RelaxationService relaxations, RateLimiter rateLimiter, NivasProperties properties) {
        this.relaxations = relaxations;
        this.rateLimiter = rateLimiter;
        this.properties = properties;
    }

    @GetMapping("/relaxations")
    @Operation(summary = "Filters to drop, a wider budget and nearby localities for a search with few results, "
            + "each with the count /search would return")
    public ResponseEntity<Relaxations> relaxations(@Valid SearchRequest request,
            @CurrentUser AppUserPrincipal principal, HttpServletRequest httpRequest) {
        NivasProperties.RateLimit.Rule rule = properties.rateLimit().search();
        rateLimiter.consume(RATE_LIMIT_BUCKET, RateLimitSubject.of(principal, httpRequest), rule.permits(),
                rule.window());
        request.requireCompleteGeo();
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, RELAXATIONS_CACHE)
                .body(relaxations.relax(request));
    }
}
