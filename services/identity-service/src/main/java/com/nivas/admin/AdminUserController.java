package com.nivas.admin;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.contracts.listing.SellerType;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Account administration (§3.7). ADMIN only: the platform guards {@code /api/v1/admin/**}. */
@RestController
@RequestMapping("/api/v1/admin/users")
@Tag(name = "Admin: accounts", description = "Deactivate accounts and relabel seller types; every change is audited")
public class AdminUserController {

    /** Optional note kept on the audit row. */
    public record ReasonRequest(@Size(max = 500) String reason) {
    }

    /** {@code reason} is required: a relabel is a judgement about someone's account. */
    public record SellerTypeRequest(@NotNull SellerType sellerType, @NotBlank @Size(max = 500) String reason) {
    }

    private final AdminUserService service;

    public AdminUserController(AdminUserService service) {
        this.service = service;
    }

    @PostMapping("/{id}/deactivate")
    @Operation(summary = "Disable an account: it can no longer sign in, its sessions end and its listings are archived")
    public ResponseEntity<Void> deactivate(@CurrentUser AppUserPrincipal admin, @PathVariable UUID id,
            @Valid @RequestBody(required = false) ReasonRequest body) {
        service.deactivate(admin.getId(), id, body == null ? null : body.reason());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/seller-type")
    @Operation(summary = "Relabel a seller as an owner or an agent; their listings follow")
    public AdminUserService.SellerTypeResult sellerType(@CurrentUser AppUserPrincipal admin, @PathVariable UUID id,
            @Valid @RequestBody SellerTypeRequest body) {
        return service.relabel(admin.getId(), id, body.sellerType(), body.reason());
    }
}
