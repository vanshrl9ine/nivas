package com.nivas.placement;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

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
     * teardown). A paid booking is credited for the days not delivered. The
     * admin and their reason are audited (B2-W2-6). The body
     * {@code {"reason": "…"}} is required (DEC-92 f): no body, or a blank
     * reason, is 400.
     */
    @PostMapping("/{id}/cancel")
    @Operation(summary = "Cancel a placement and release its slot")
    public ResponseEntity<Void> cancel(@PathVariable UUID id, @CurrentUser AppUserPrincipal admin,
            @Valid @RequestBody CancelRequest body) {
        releases.adminCancel(id, admin.getId(), body.reason());
        return ResponseEntity.noContent().build();
    }

    /** Why the placement is cancelled; written to the admin audit. */
    public record CancelRequest(@NotBlank @Size(max = 500) String reason) {
    }
}
