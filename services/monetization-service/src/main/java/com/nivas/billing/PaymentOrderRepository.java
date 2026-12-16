package com.nivas.billing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.billing.domain.OrderStatus;
import com.nivas.billing.domain.PaymentOrder;

public interface PaymentOrderRepository extends JpaRepository<PaymentOrder, UUID> {

    /** The lookup a webhook does: the gateway knows its own id, not ours. */
    Optional<PaymentOrder> findByGatewayAndGatewayOrderId(String gateway, String gatewayOrderId);

    Page<PaymentOrder> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    Optional<PaymentOrder> findByIdAndUserId(UUID id, UUID userId);

    Optional<PaymentOrder> findByUserIdAndIdempotencyKey(UUID userId, String idempotencyKey);

    /**
     * Unpaid orders past their {@code expires_at}, oldest first.
     *
     * <p>Worth sweeping because each one may be holding a coupon use somebody
     * else could have.
     */
    @Query("SELECT o.id FROM PaymentOrder o WHERE o.status IN (com.nivas.billing.domain.OrderStatus.PENDING, "
            + "com.nivas.billing.domain.OrderStatus.FAILED) AND o.expiresAt < :now ORDER BY o.expiresAt")
    List<UUID> findExpiredIds(@Param("now") Instant now, Pageable page);

    /** Pending orders old enough that a webhook should have come, for reconciliation (§A5.3). */
    @Query("SELECT o.id FROM PaymentOrder o WHERE o.status = com.nivas.billing.domain.OrderStatus.PENDING "
            + "AND o.createdAt < :before ORDER BY o.createdAt")
    List<UUID> findPendingIdsCreatedBefore(@Param("before") Instant before, Pageable page);

    /** Whether an order has been retried already: one retry per order (B2-W2-1). */
    boolean existsByRetryOf(UUID retryOf);

    long countByUserIdAndStatus(UUID userId, OrderStatus status);

    /** Refunds still owed, oldest first, for the retry job. */
    List<PaymentOrder> findTop50ByStatusOrderByUpdatedAtAsc(OrderStatus status);
}
