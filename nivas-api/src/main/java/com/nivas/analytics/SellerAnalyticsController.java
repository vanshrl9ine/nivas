package com.nivas.analytics;

import java.util.UUID;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.analytics.dto.AnalyticsDtos.ListingAnalytics;
import com.nivas.analytics.dto.AnalyticsDtos.PortfolioOverview;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * The seller's dashboard.
 *
 * <p>Every method is scoped to the caller. Views and enquiry counts are
 * commercially sensitive — knowing which of a rival's listings is drawing
 * interest is worth money — so ownership is checked in the service rather than
 * trusted from a path parameter.
 */
@RestController
@RequestMapping("/api/v1/analytics")
@PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
@Tag(name = "Seller analytics", description = "Performance of a seller's own listings")
public class SellerAnalyticsController {

    private final SellerAnalyticsService analyticsService;

    public SellerAnalyticsController(SellerAnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    @GetMapping("/overview")
    @Operation(summary = "Portfolio performance, with the previous period for comparison")
    public PortfolioOverview overview(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(defaultValue = "30") @Min(7) @Max(365) int days) {
        return analyticsService.overview(principal.getId(), days);
    }

    @GetMapping("/listings/{propertyId}")
    @Operation(summary = "One listing's views, enquiry funnel and price against the market")
    public ListingAnalytics listing(
            @PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(defaultValue = "30") @Min(7) @Max(365) int days) {
        return analyticsService.forListing(propertyId, principal.getId(), days);
    }
}
