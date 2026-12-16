package com.nivas.placement;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** ADMIN only: the shared security chain guards {@code /api/v1/admin/**}. */
@RestController
@RequestMapping("/api/v1/admin/placements")
@Tag(name = "Placements (admin)")
public class AdminPlacementController {

    private final PlacementReleaseService releases;

    public AdminPlacementController(PlacementReleaseService releases) {
        this.releases = releases;
    }

    /**
     * Ends a placement now and puts its slot back on sale (support, UAT-238
     * teardown). A paid booking is credited for the days not delivered.
     */
    @PostMapping("/{id}/cancel")
    @Operation(summary = "Cancel a placement and release its slot")
    public ResponseEntity<Void> cancel(@PathVariable UUID id) {
        releases.adminCancel(id);
        return ResponseEntity.noContent().build();
    }
}
