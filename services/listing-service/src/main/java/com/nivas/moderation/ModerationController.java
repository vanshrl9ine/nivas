package com.nivas.moderation;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.PageResponse;
import com.nivas.place.PlaceProblems.InvalidParameter;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** The moderators' API (§3.13, BE1-15). Admins only; everyone else gets 403. */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Moderation", description = "Listing moderation (admin)")
public class ModerationController {

    public record TakedownRequest(@NotNull TakedownReason reasonCode, @Size(max = 1000) String note) {
    }

    public record DismissRequest(@Size(max = 1000) String note) {
    }

    private final ModerationService moderation;

    public ModerationController(ModerationService moderation) {
        this.moderation = moderation;
    }

    @GetMapping("/api/v1/admin/moderation/queue")
    @Operation(summary = "A moderation queue: REPORTS, NEW_SELLERS or AUTO_FLAGGED")
    public PageResponse<ModerationQueue.Item> queue(@RequestParam ModerationQueue.Type type,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        requirePage(page, size);
        return moderation.queue(type, page, size);
    }

    @PostMapping("/api/v1/admin/listings/{id}/acknowledge")
    @Operation(summary = "Start handling a listing's reports and flags")
    public ResponseEntity<Void> acknowledge(@PathVariable UUID id, @CurrentUser AppUserPrincipal admin) {
        moderation.acknowledge(id, admin.getId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/admin/listings/{id}/takedown")
    @Operation(summary = "Take a listing down (410 publicly); the seller and reporters are told")
    public ModerationService.AdminListing takedown(@PathVariable UUID id, @Valid @RequestBody TakedownRequest body,
            @CurrentUser AppUserPrincipal admin) {
        return moderation.takedown(id, admin.getId(), body.reasonCode(), blankToNull(body.note()));
    }

    @PostMapping("/api/v1/admin/listings/{id}/restore")
    @Operation(summary = "Put a taken-down or held listing back live")
    public ModerationService.AdminListing restore(@PathVariable UUID id, @CurrentUser AppUserPrincipal admin) {
        return moderation.restore(id, admin.getId());
    }

    @PostMapping("/api/v1/admin/listings/{id}/reports/dismiss")
    @Operation(summary = "Close a listing's open reports without action; reporters are told")
    public ResponseEntity<Void> dismiss(@PathVariable UUID id,
            @Valid @RequestBody(required = false) DismissRequest body, @CurrentUser AppUserPrincipal admin) {
        moderation.dismiss(id, admin.getId(), body == null ? null : blankToNull(body.note()));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/admin/moderation/audit")
    @Operation(summary = "Every moderator action on a listing, oldest first")
    public List<ModerationAudit.Entry> audit(@RequestParam UUID listingId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        requirePage(page, size);
        return moderation.audit(listingId, page, size);
    }

    private static void requirePage(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new InvalidParameter("page must be 0 or more and size between 1 and 100");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
