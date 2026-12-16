package com.nivas.billing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.billing.domain.Subscription;
import com.nivas.billing.domain.SubscriptionStatus;

public interface SubscriptionRepository extends JpaRepository<Subscription, UUID> {

    Optional<Subscription> findByUserIdAndStatus(UUID userId, SubscriptionStatus status);

    List<Subscription> findByUserIdOrderByStartedAtDesc(UUID userId);

    /**
     * ACTIVE subscriptions whose period has ended.
     *
     * <p>Matters more than it looks: the partial unique index only permits one
     * ACTIVE row per user, so a stale ACTIVE row would block the user from ever
     * buying again. Returned as ids, not a bulk UPDATE, because each expiry must
     * also record an entitlement event for its user.
     */
    @Query("""
            SELECT s.id FROM Subscription s
            WHERE s.status = com.nivas.billing.domain.SubscriptionStatus.ACTIVE
              AND s.expiresAt IS NOT NULL AND s.expiresAt < :now
            ORDER BY s.expiresAt
            """)
    List<UUID> findLapsedIds(@Param("now") Instant now, Pageable pageable);

    /**
     * Starts a plan unless the user already has an active one.
     *
     * <p>{@code ON CONFLICT DO NOTHING} against {@code uq_subscriptions_one_active}:
     * the first read of a new user's entitlements creates their free plan, and
     * a dashboard loading several widgets at once used to race into 409s
     * (API-7). The loser now simply reads the winner's row.
     */
    @Modifying
    @Query(value = """
            INSERT INTO subscriptions (user_id, package_id, status, started_at, expires_at)
            VALUES (:user, :package, 'ACTIVE', :startedAt, :expiresAt)
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    int insertActiveIfAbsent(@Param("user") UUID userId, @Param("package") UUID packageId,
            @Param("startedAt") Instant startedAt, @Param("expiresAt") Instant expiresAt);
}
