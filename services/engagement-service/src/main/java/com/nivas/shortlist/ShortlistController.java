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

import com.nivas.web.AnonymousViewerKey;
import com.nivas.listingref.ListingCard;
import com.nivas.listingref.ListingReplica;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonResponse;
import com.nivas.shortlist.dto.ShortlistDtos.SaveRequest;
import com.nivas.shortlist.dto.ShortlistDtos.SavedListing;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Shortlist", description = "Saved homes, recently viewed, and comparison")
public class ShortlistController {

    private static final int RECENT_LIMIT = 12;

    private final ShortlistService shortlist;
    private final RecentlyViewedService recentlyViewed;
    private final ListingReplica replica;

    public ShortlistController(ShortlistService shortlist, RecentlyViewedService recentlyViewed,
            ListingReplica replica) {
        this.shortlist = shortlist;
        this.recentlyViewed = recentlyViewed;
        this.replica = replica;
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
     * <p>Keyed by the signed-in user where there is one, and otherwise by the
     * same hashed client fingerprint listing-service attaches to the view events
     * — the feature is most useful to someone who has not signed up yet, which is
     * exactly when they are least willing to.
     *
     * <p>Listings that have since gone off the market stay in the trail, marked
     * unavailable: "the flat I looked at yesterday is gone" is information.
     */
    @GetMapping("/me/recently-viewed")
    @Operation(summary = "The last dozen listings this viewer opened")
    public List<ListingCard> recentlyViewed(@CurrentUser AppUserPrincipal principal,
            HttpServletRequest request) {

        List<UUID> ids = principal != null
                ? recentlyViewed.recentForUser(principal.getId(), RECENT_LIMIT)
                : recentlyViewed.recentForAnonymous(AnonymousViewerKey.of(request), RECENT_LIMIT);
        return replica.cards(ids);
    }
}
