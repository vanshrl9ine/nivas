package com.nivas.billing.details;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** The caller's billing details (§3.14, BE2-21). Signed-in callers only; there is no admin view. */
@RestController
@RequestMapping("/api/v1/me/billing-details")
@Tag(name = "Billing", description = "Packages, checkout and entitlements")
public class BillingDetailsController {

    private final BillingDetailsService service;

    public BillingDetailsController(BillingDetailsService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "The caller's billing details; 204 when none are saved")
    public ResponseEntity<BillingDetailsResponse> get(@CurrentUser AppUserPrincipal principal) {
        return service.find(principal.getId())
                .map(details -> ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                        .body(BillingDetailsResponse.from(details)))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore().cachePrivate())
                        .build());
    }

    @PutMapping
    @Operation(summary = "Save the caller's billing details; used from their next invoice on")
    public ResponseEntity<BillingDetailsResponse> put(@Valid @RequestBody BillingDetailsRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(BillingDetailsResponse.from(service.save(principal.getId(), request)));
    }

    /**
     * @param gstin     optional; when given it must be valid, and it decides {@code stateCode}
     * @param stateCode required without a GSTIN; ignored with one
     */
    public record BillingDetailsRequest(
            @NotBlank @Size(max = 160) String legalName,
            String gstin,
            @NotBlank @Size(max = 200) String addressLine1,
            @Size(max = 200) String addressLine2,
            @NotBlank @Size(max = 80) String city,
            String stateCode,
            @NotBlank @Pattern(regexp = "\\s*[1-9][0-9]{5}\\s*", message = "must be a six-digit PIN code")
            String pincode) {
    }

    public record BillingDetailsResponse(String legalName, String gstin, String addressLine1, String addressLine2,
            String city, String stateCode, String pincode) {

        static BillingDetailsResponse from(BillingDetails d) {
            return new BillingDetailsResponse(d.legalName(), d.gstin(), d.addressLine1(), d.addressLine2(), d.city(),
                    d.stateCode(), d.pincode());
        }
    }
}
