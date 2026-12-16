package com.nivas.billing;

import java.time.Instant;
import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.billing.domain.Subscription;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** ADMIN only: the shared security chain guards {@code /api/v1/admin/**}. */
@RestController
@RequestMapping("/api/v1/admin/subscriptions")
@Tag(name = "Subscriptions (admin)")
public class AdminSubscriptionController {

    private final BillingService billing;

    public AdminSubscriptionController(BillingService billing) {
        this.billing = billing;
    }

    /**
     * Ends a plan now (refunds, abuse). The seller drops to the free tier and
     * listing-service is told through {@code billing.entitlement-changed}.
     */
    @PostMapping("/{id}/cancel")
    @Operation(summary = "Cancel a subscription immediately")
    public CancelledSubscription cancel(@PathVariable UUID id) {
        Subscription subscription = billing.cancel(id);
        return new CancelledSubscription(subscription.getId(), subscription.getUserId(),
                subscription.getSalesPackage().getCode(), subscription.getStatus().name(),
                subscription.getExpiresAt());
    }

    public record CancelledSubscription(UUID id, UUID userId, String packageCode, String status,
            Instant expiresAt) {
    }
}
