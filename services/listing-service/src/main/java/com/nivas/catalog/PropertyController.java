package com.nivas.catalog;

import com.nivas.contracts.listing.*;
import java.time.Duration;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.views.ViewCounterService;
import com.nivas.catalog.snapshot.ListingQuality;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.catalog.dto.PropertyDtos.OwnerListingResponse;
import com.nivas.catalog.dto.PropertyDtos.PropertyDetailResponse;
import com.nivas.catalog.dto.PropertyDtos.StatusChangeRequest;
import com.nivas.catalog.dto.PropertyDtos.UpsertPropertyRequest;
import com.nivas.common.BotUserAgents;
import com.nivas.common.PageResponse;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;
import com.nivas.web.AnonymousViewerKey;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/properties")
@Tag(name = "Properties", description = "Listing lifecycle and detail")
public class PropertyController {

    /** Beacons per client IP per minute (§3.2). */
    static final int VIEW_BEACONS_PER_MINUTE = 120;

    private final PropertyService propertyService;
    private final ViewCounterService viewCounter;
    private final RateLimiter rateLimiter;
    private final BotUserAgents bots;

    public PropertyController(PropertyService propertyService, ViewCounterService viewCounter,
            RateLimiter rateLimiter, BotUserAgents bots) {
        this.propertyService = propertyService;
        this.viewCounter = viewCounter;
        this.rateLimiter = rateLimiter;
        this.bots = bots;
    }

    /**
     * The public detail. No longer counts a view: server renderers, crawlers
     * and CDNs all read it, so a count here measured traffic, not people. The
     * browser sends {@link #view} instead.
     */
    @GetMapping("/{propertyId}")
    @Operation(summary = "Public listing detail")
    public ResponseEntity<PropertyDetailResponse> get(@PathVariable UUID propertyId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=60")
                .body(propertyService.getPublicDetail(propertyId));
    }

    /**
     * The browser's view beacon. 204 for any live listing, including when the
     * view is not counted: a repeat within the window, a known bot, or the owner
     * looking at their own listing. The view event also drives "recently viewed"
     * in engagement-service and trending in search-service; neither is called
     * from here.
     */
    @PostMapping("/{propertyId}/views")
    @Operation(summary = "Count a view of a live listing (browser beacon)")
    public ResponseEntity<Void> view(@PathVariable UUID propertyId, @CurrentUser AppUserPrincipal principal,
            HttpServletRequest request) {
        rateLimiter.consume("listing-views", "ip:" + RateLimitSubject.clientIp(request), VIEW_BEACONS_PER_MINUTE,
                Duration.ofMinutes(1));
        PropertyService.ViewTarget target = propertyService.viewTarget(propertyId);
        boolean own = principal != null && principal.getId().equals(target.ownerId());
        if (!own && !bots.isBot(request.getHeader(HttpHeaders.USER_AGENT))) {
            viewCounter.recordView(propertyId, target.ownerId(), target.city(),
                    principal == null ? null : principal.getId(), viewerKey(principal, request));
        }
        return ResponseEntity.noContent().build();
    }

    /** Whether the signed-in caller owns the listing, so the page can offer "Manage" instead of "Contact". */
    @GetMapping("/{propertyId}/viewer")
    @Operation(summary = "Is this listing the caller's own?")
    public ResponseEntity<java.util.Map<String, Boolean>> viewer(@PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(java.util.Map.of("own", propertyService.isOwnedBy(propertyId, principal.getId())));
    }

    /** BE1-10: {@code size} above this is a 400, not silently capped. */
    static final int MINE_MAX_PAGE_SIZE = 100;

    static final java.util.Set<String> MINE_SORTS = java.util.Set.of("updatedAt", "publishedAt", "price", "status",
            "id");

    /**
     * The caller's listings, newest change first. Every order ends in {@code id}
     * (BE1-10), so listings saved in the same instant never repeat or vanish
     * between pages.
     */
    @GetMapping("/mine")
    @Operation(summary = "The caller's own listings, including drafts")
    public ResponseEntity<PageResponse<OwnerListingResponse>> listMine(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(required = false) PropertyStatus status,
            @PageableDefault(size = 20, sort = { "updatedAt", "id" },
                    direction = org.springframework.data.domain.Sort.Direction.DESC) Pageable pageable) {
        Pageable checked = com.nivas.common.Pageables.checked(pageable, MINE_MAX_PAGE_SIZE, MINE_SORTS,
                org.springframework.data.domain.Sort.Order.desc("id"));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(propertyService.listMine(principal.getId(), status, checked));
    }

    @GetMapping("/{propertyId}/manage")
    @Operation(summary = "Owner's view of a listing, including drafts and private fields")
    public PropertyDetailResponse getForOwner(@PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal) {
        return propertyService.getForOwner(propertyId, principal);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Create a listing (starts as a draft)")
    public PropertyDetailResponse create(@Valid @RequestBody UpsertPropertyRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return propertyService.create(request, principal);
    }

    @PutMapping("/{propertyId}")
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Replace a listing's details")
    public PropertyDetailResponse update(@PathVariable UUID propertyId,
            @Valid @RequestBody UpsertPropertyRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return propertyService.update(propertyId, request, principal);
    }

    @PatchMapping("/{propertyId}/status")
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Publish, mark sold/rented, or return to draft")
    public PropertyDetailResponse changeStatus(@PathVariable UUID propertyId,
            @Valid @RequestBody StatusChangeRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return propertyService.changeStatus(propertyId, request.status(), request.reason(), principal);
    }

    @PostMapping("/{propertyId}/refresh")
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Confirm the listing is still available; extends its expiry (once a day)")
    public PropertyDetailResponse refresh(@PathVariable UUID propertyId, @CurrentUser AppUserPrincipal principal) {
        return propertyService.refresh(propertyId, principal);
    }

    @PostMapping("/{propertyId}/repost")
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Bring an expired listing back live with everything intact")
    public PropertyDetailResponse repost(@PathVariable UUID propertyId, @CurrentUser AppUserPrincipal principal) {
        return propertyService.repost(propertyId, principal);
    }

    @GetMapping("/{propertyId}/quality")
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Listing quality score and the fixes that would raise it")
    public ListingQuality.Result quality(@PathVariable UUID propertyId, @CurrentUser AppUserPrincipal principal) {
        return propertyService.quality(propertyId, principal);
    }

    @DeleteMapping("/{propertyId}")
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Archive a listing (soft delete)")
    public ResponseEntity<Void> archive(@PathVariable UUID propertyId,
            @RequestParam(required = false) String reason,
            @CurrentUser AppUserPrincipal principal) {
        // Same rule as the PATCH body: refused, not silently cut short.
        if (reason != null && reason.length() > 32) {
            throw new com.nivas.common.exception.BadRequestException("A reason can be at most 32 characters");
        }
        propertyService.archive(propertyId, reason, principal);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{propertyId}/verify")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Mark a listing as verified")
    public PropertyDetailResponse verify(@PathVariable UUID propertyId) {
        return propertyService.verify(propertyId);
    }

    private static String viewerKey(AppUserPrincipal principal, HttpServletRequest request) {
        return principal != null ? "u:" + principal.getId() : AnonymousViewerKey.of(request);
    }
}
