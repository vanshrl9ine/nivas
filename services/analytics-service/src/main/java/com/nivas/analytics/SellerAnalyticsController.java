package com.nivas.analytics;

import java.util.List;
import java.util.UUID;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.analytics.dto.AnalyticsDtos.ListingAnalytics;
import com.nivas.analytics.dto.AnalyticsDtos.ListingFunnel;
import com.nivas.analytics.dto.AnalyticsDtos.PortfolioOverview;
import com.nivas.analytics.dto.AnalyticsDtos.PriceEstimate;
import com.nivas.analytics.dto.AnalyticsDtos.PricePosition;
import com.nivas.analytics.dto.AnalyticsDtos.ResponseTimeStats;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;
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
@Validated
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

    @GetMapping("/listings/{propertyId}/funnel")
    @Operation(summary = "Views to leads to responses for one listing, over the last 7 and 30 days")
    public ListingFunnel listingFunnel(
            @PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal) {
        return analyticsService.funnel(propertyId, principal.getId());
    }

    @GetMapping("/funnel")
    @Operation(summary = "Views to leads to responses for every published listing, busiest first")
    public List<ListingFunnel> funnels(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(defaultValue = "30") @Min(7) @Max(365) int days) {
        return analyticsService.funnels(principal.getId(), days);
    }

    @GetMapping("/response-time")
    @Operation(summary = "How quickly the seller answers enquiries")
    public ResponseTimeStats responseTime(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(defaultValue = "30") @Min(7) @Max(365) int days) {
        return analyticsService.responseTime(principal.getId(), days);
    }

    @GetMapping("/listings/{propertyId}/price-position")
    @Operation(summary = "Price per sq ft against comparable live listings, as a percentile and a band")
    public PricePosition pricePosition(
            @PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal) {
        return analyticsService.pricePosition(propertyId, principal.getId());
    }

    /**
     * Shown while a listing is being drafted, so it needs no listing id: the
     * seller has not saved anything yet.
     */
    @GetMapping("/price-estimate")
    @Operation(summary = "Suggested asking-price range from comparable live listings")
    public PriceEstimate priceEstimate(
            @RequestParam String city,
            @RequestParam(required = false) UUID localityId,
            @RequestParam PropertyType propertyType,
            @RequestParam(required = false) @Min(0) @Max(20) Short bedrooms,
            @RequestParam ListingType listingType,
            @RequestParam @Min(50) @Max(1_000_000) int areaSqft) {
        return analyticsService.priceEstimate(city, localityId, propertyType, bedrooms, listingType, areaSqft);
    }
}
