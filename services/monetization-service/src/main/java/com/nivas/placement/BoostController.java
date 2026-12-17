package com.nivas.placement;

import java.time.LocalDate;
import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nivas.billing.OrderPlacements;
import com.nivas.billing.creditnote.CreditNoteService.CreditNote;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.domain.Placement;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** A buyer managing their own boosts (§3.14 Boosts, F-09, BE2-20). Signed in; the buyer only, else 404. */
@RestController
@RequestMapping("/api/v1/placements")
@Tag(name = "Boosts")
public class BoostController {

    private final BoostManagementService boosts;
    private final PlacementService placementService;
    private final ListingRefRepository listings;

    public BoostController(BoostManagementService boosts, PlacementService placementService,
            ListingRefRepository listings) {
        this.boosts = boosts;
        this.placementService = placementService;
        this.listings = listings;
    }

    public record MoveRequest(@NotNull UUID targetListingId) {
    }

    /** A placement after a move or an end. */
    public record PlacementView(UUID placementId, UUID orderId, UUID listingId, String surface, String scopeKey,
            String scopeName, LocalDate startsOn, LocalDate endsOn, String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate releasedOn,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID movedFrom) {
    }

    /** {@code POST /placements/{id}/end}: the placement, and the credit note for the days not run (null if none). */
    public record EndResponse(PlacementView placement, CreditNote creditNote) {
    }

    @PostMapping("/{id}/move")
    @Operation(summary = "Move a running boost to another of your live listings in the same scope; "
            + "it keeps its end date")
    public PlacementView move(@PathVariable UUID id, @Valid @RequestBody MoveRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return view(boosts.move(id, request.targetListingId(), principal.getId()).placement());
    }

    @PostMapping("/{id}/end")
    @Operation(summary = "End a boost now; a paid one is credited for the days it will not run")
    public EndResponse end(@PathVariable UUID id, @CurrentUser AppUserPrincipal principal) {
        BoostManagementService.Outcome outcome = boosts.end(id, principal.getId());
        return new EndResponse(view(outcome.placement()), outcome.creditNote().orElse(null));
    }

    private PlacementView view(Placement p) {
        return new PlacementView(p.getId(), p.getOrderId(), p.getPropertyId(), p.getSurface().name(), p.getScopeKey(),
                OrderPlacements.scopeName(p, listings.findById(p.getPropertyId())), p.getStartsOn(), p.getEndsOn(),
                OrderPlacements.status(p, placementService.today()), p.getReleasedOn(), p.getMovedFrom());
    }
}
