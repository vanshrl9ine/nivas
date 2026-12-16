package com.nivas.catalog;

import com.nivas.contracts.listing.*;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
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
import com.nivas.common.PageResponse;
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

    private final PropertyService propertyService;
    private final ViewCounterService viewCounter;

    public PropertyController(PropertyService propertyService, ViewCounterService viewCounter) {
        this.propertyService = propertyService;
        this.viewCounter = viewCounter;
    }

    @GetMapping("/{propertyId}")
    @Operation(summary = "Public listing detail")
    public PropertyDetailResponse get(@PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal,
            HttpServletRequest request) {

        PropertyDetailResponse response = propertyService.getPublicDetail(propertyId);

        // Recorded after the lookup succeeds, so a 404 does not inflate the count.
        // The view event also drives "recently viewed" in engagement-service and
        // trending in search-service; neither is called from here, so a slow
        // consumer never slows a page view.
        viewCounter.recordView(propertyId, response.owner().id(), response.city(),
                principal == null ? null : principal.getId(), viewerKey(principal, request));
        return response;
    }

    @GetMapping("/mine")
    @Operation(summary = "The caller's own listings, including drafts")
    public PageResponse<OwnerListingResponse> listMine(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(required = false) PropertyStatus status,
            @PageableDefault(size = 20) Pageable pageable) {
        return propertyService.listMine(principal.getId(), status, pageable);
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
