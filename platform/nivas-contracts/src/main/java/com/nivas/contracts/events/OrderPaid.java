package com.nivas.contracts.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** A payment confirmed by the provider's webhook. Drives receipts and analytics. */
public record OrderPaid(
        UUID orderId,
        UUID userId,
        UUID listingId,
        String packageCode,
        String packageName,
        BigDecimal amount,
        String currency,
        Instant paidAt) {
}
