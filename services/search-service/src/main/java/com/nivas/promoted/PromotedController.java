package com.nivas.promoted;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.promoted.PromotedDtos.InternalPromotedRequest;
import com.nivas.promoted.PromotedDtos.InternalPromotedResponse;
import com.nivas.promoted.PromotedDtos.PromotedResponse;
import com.nivas.promoted.PromotedDtos.Served;
import com.nivas.search.dto.SearchDtos.SearchRequest;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * Promoted cards for search pages, landings, hubs and the listing page
 * (§3.10). Public and never personalised: the caller's identity is not read,
 * so one cached response serves everyone. The page's own results come from
 * {@code /api/v1/search}, which this never touches.
 */
@RestController
@Tag(name = "Promoted", description = "Paid placements that match the page's own query")
public class PromotedController {

    public static final String CACHE = "public, max-age=60";
    public static final String FAIL_OPEN_CACHE = "public, max-age=10";
    static final String ROBOTS = "X-Robots-Tag";

    private final PromotedService promoted;

    public PromotedController(PromotedService promoted) {
        this.promoted = promoted;
    }

    @GetMapping("/api/v1/search/promoted")
    @Operation(summary = "Paid listings for the given surfaces that match the page's search")
    public ResponseEntity<PromotedResponse> promoted(
            @RequestParam(required = false) String surfaces,
            @RequestParam(required = false) String forListing,
            @Valid SearchRequest request) {
        Served<PromotedResponse> served = promoted.serve(surfaces, forListing, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, served.degraded() ? FAIL_OPEN_CACHE : CACHE)
                .header(ROBOTS, "noindex")
                .body(served.body());
    }

    /** The alert-email sponsor (F-07), for engagement-service; service token only (/internal/**). */
    @Hidden
    @PostMapping("/internal/search/promoted")
    public InternalPromotedResponse internal(@RequestBody InternalPromotedRequest request) {
        return promoted.alert(request);
    }
}
