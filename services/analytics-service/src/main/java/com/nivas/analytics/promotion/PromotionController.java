package com.nivas.analytics.promotion;

import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.analytics.promotion.PromotionDtos.ClickRequest;
import com.nivas.analytics.promotion.PromotionDtos.ClickResponse;
import com.nivas.analytics.promotion.PromotionDtos.EventsRequest;
import com.nivas.analytics.promotion.PromotionDtos.PlacementStats;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** Promotion counting endpoints (§3.11). */
@RestController
@Tag(name = "Promotion counting", description = "Impressions, clicks and leads of paid placements")
public class PromotionController {

    /** Set by the gateway when the website's server sent the trusted edge key (§3.8); clients cannot set it. */
    static final String EDGE_TRUSTED = "X-Nivas-Edge-Trusted";

    private final PromotionService promotions;

    public PromotionController(PromotionService promotions) {
        this.promotions = promotions;
    }

    @PostMapping("/api/v1/analytics/promotion-events")
    @Operation(summary = "Report promoted cards seen or clicked on a page view")
    public ResponseEntity<Void> events(@RequestBody(required = false) EventsRequest body,
            @CurrentUser AppUserPrincipal principal,
            @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent,
            HttpServletRequest request) {
        promotions.intake(body, userAgent, principal == null ? null : principal.getId(),
                RateLimitSubject.clientIp(request));
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/api/v1/analytics/promotion-clicks")
    @Operation(summary = "Record a click on a promoted link and say where to send the visitor")
    public ClickResponse click(@RequestBody(required = false) ClickRequest body,
            @RequestHeader(value = EDGE_TRUSTED, required = false) String edgeTrusted) {
        return promotions.click(body, "true".equalsIgnoreCase(edgeTrusted));
    }

    /** For monetization's delivery report (BE2-18); service token only (/internal/**). */
    @Hidden
    @GetMapping("/internal/analytics/placements/stats")
    public List<PlacementStats> stats(@RequestParam(required = false) String ids,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        return promotions.stats(ids, from, to);
    }
}
