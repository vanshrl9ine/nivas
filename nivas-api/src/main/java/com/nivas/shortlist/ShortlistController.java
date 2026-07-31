package com.nivas.shortlist;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.search.PropertyLookup;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonResponse;
import com.nivas.shortlist.dto.ShortlistDtos.SaveRequest;
import com.nivas.shortlist.dto.ShortlistDtos.SavedListing;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Shortlist", description = "Saved homes, recently viewed, and comparison")
public class ShortlistController {

    private static final int RECENT_LIMIT = 12;

    private final ShortlistService shortlist;
    private final RecentlyViewedService recentlyViewed;
    private final PropertyLookup lookup;

    public ShortlistController(ShortlistService shortlist, RecentlyViewedService recentlyViewed,
            PropertyLookup lookup) {
        this.shortlist = shortlist;
        this.recentlyViewed = recentlyViewed;
        this.lookup = lookup;
    }

    /** PUT, not POST — saving is idempotent, and a double-tapped heart must be safe. */
    @PutMapping("/shortlist/{propertyId}")
    @Operation(summary = "Save a listing, or edit the note on one already saved")
    public ResponseEntity<Void> save(@PathVariable UUID propertyId,
            @Valid @RequestBody(required = false) SaveRequest request,
            @CurrentUser AppUserPrincipal principal) {

        shortlist.save(principal.getId(), propertyId, request == null ? null : request.note());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/shortlist/{propertyId}")
    @Operation(summary = "Remove a saved listing")
    public ResponseEntity<Void> remove(@PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal) {
        shortlist.remove(principal.getId(), propertyId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/shortlist")
    @Operation(summary = "Everything this buyer has saved, newest first")
    public List<SavedListing> saved(@CurrentUser AppUserPrincipal principal) {
        return shortlist.saved(principal.getId());
    }

    @GetMapping("/compare")
    @Operation(summary = "Two to four listings side by side, with the differing rows marked")
    public ComparisonResponse compare(@RequestParam List<UUID> ids) {
        return shortlist.compare(ids);
    }

    /**
     * Recently viewed.
     *
     * <p>Keyed by the signed-in user where there is one, and by an opaque client
     * token otherwise — the feature is most useful to someone who has not signed
     * up yet, which is exactly when they are least willing to.
     */
    @GetMapping("/me/recently-viewed")
    @Operation(summary = "The last dozen listings this viewer opened")
    public List<PropertySummary> recentlyViewed(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(required = false) String clientId) {

        String viewerKey = principal != null ? principal.getId().toString() : clientId;
        return lookup.byIds(recentlyViewed.recent(viewerKey, RECENT_LIMIT));
    }
}
