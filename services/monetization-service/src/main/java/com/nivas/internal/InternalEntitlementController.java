package com.nivas.internal;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.billing.BillingService;
import com.nivas.contracts.events.EntitlementChanged;

import io.swagger.v3.oas.annotations.Hidden;

/**
 * Service-to-service read of a seller's plan, for listing-service when its
 * replica would refuse a publish and may only be behind (W3-QA1-BE1-3). Needs a
 * service token, like the rest of {@code /internal/**}, and is not routed by
 * the gateway. Same body as the {@code billing.entitlement-changed} event.
 */
@Hidden
@RestController
public class InternalEntitlementController {

    private final BillingService billing;

    public InternalEntitlementController(BillingService billing) {
        this.billing = billing;
    }

    @GetMapping("/internal/entitlements/{userId}")
    public EntitlementChanged current(@PathVariable UUID userId) {
        return billing.currentEntitlement(userId);
    }
}
