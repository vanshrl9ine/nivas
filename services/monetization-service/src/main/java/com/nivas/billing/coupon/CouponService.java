package com.nivas.billing.coupon;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.SalesPackageRepository;
import com.nivas.billing.coupon.CouponDtos.CouponResponse;
import com.nivas.billing.coupon.CouponDtos.CreateCouponRequest;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ConflictException;

/**
 * Coupons: validation, atomic redemption, and release when an order fails.
 *
 * <p>The concurrency story is one statement. {@link #redeem} increments
 * {@code redeemed_count} with an UPDATE whose WHERE clause re-checks the limit,
 * the window and the active flag. Postgres evaluates that under the row lock:
 * a second transaction racing for the same coupon blocks until the first
 * commits, then re-evaluates the WHERE against the new count. Twenty concurrent
 * checkouts on a five-use coupon therefore produce exactly five updates of one
 * row and fifteen updates of zero rows — no lost update, no over-redemption.
 *
 * <p>The per-user limit piggybacks on the same lock: it is counted only after
 * the increment has taken the coupon's row lock, so two concurrent checkouts by
 * one user are serialised and the second sees the first's redemption.
 */
@Service
public class CouponService {

    private static final Logger log = LoggerFactory.getLogger(CouponService.class);

    private final CouponRepository coupons;
    private final SalesPackageRepository packages;
    private final JdbcClient jdbc;
    private final Clock clock;

    public CouponService(CouponRepository coupons, SalesPackageRepository packages, JdbcClient jdbc, Clock clock) {
        this.coupons = coupons;
        this.packages = packages;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The result of a successful redemption, for the order to record. */
    public record Redemption(UUID couponId, String code, long discountPaise) {
    }

    /**
     * Validates and counts a coupon against an order that has been saved but
     * not yet sent to the gateway. Must run in the checkout transaction, so a
     * later failure in checkout gives the redemption back by rolling it back.
     *
     * @throws BadRequestException when the code is unknown, expired or not for this package
     * @throws ConflictException   when the coupon or the buyer's share of it is used up
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Redemption redeem(String rawCode, UUID userId, String packageCode, long pricePaise, UUID orderId) {
        String code = Coupon.normalise(rawCode);
        Instant now = clock.instant();

        Coupon coupon = coupons.findByCode(code)
                .orElseThrow(() -> new BadRequestException("Coupon " + code + " does not exist"));
        if (!coupon.isValidAt(now)) {
            throw new BadRequestException("Coupon " + code + " is not valid right now");
        }
        if (!coupon.appliesTo(packageCode)) {
            throw new BadRequestException("Coupon " + code + " cannot be used for " + packageCode);
        }
        long discount = coupon.discountFor(pricePaise);
        if (discount <= 0) {
            throw new BadRequestException("Coupon " + code + " takes nothing off this package");
        }

        int updated = jdbc.sql("""
                UPDATE coupons
                SET redeemed_count = redeemed_count + 1, updated_at = now()
                WHERE id = :id
                  AND active
                  AND valid_from <= :now
                  AND (valid_until IS NULL OR valid_until > :now)
                  AND (max_redemptions IS NULL OR redeemed_count < max_redemptions)
                """)
                .param("id", coupon.getId())
                .param("now", java.sql.Timestamp.from(now))
                .update();
        if (updated == 0) {
            throw new ConflictException("Coupon " + code + " has been fully redeemed");
        }

        if (coupon.getPerUserLimit() != null) {
            long mine = jdbc.sql("SELECT count(*) FROM coupon_redemptions WHERE coupon_id = :id AND user_id = :user")
                    .param("id", coupon.getId())
                    .param("user", userId)
                    .query(Long.class)
                    .single();
            if (mine >= coupon.getPerUserLimit()) {
                // Throwing rolls back the increment above along with the order.
                throw new ConflictException("You have already used coupon " + code
                        + (coupon.getPerUserLimit() == 1 ? "" : " " + coupon.getPerUserLimit() + " times"));
            }
        }

        jdbc.sql("""
                INSERT INTO coupon_redemptions (coupon_id, user_id, order_id) VALUES (:coupon, :user, :order)
                """)
                .param("coupon", coupon.getId())
                .param("user", userId)
                .param("order", orderId)
                .update();

        return new Redemption(coupon.getId(), coupon.getCode(), discount);
    }

    /**
     * Gives a redemption back when its order fails or is abandoned, so an
     * unpaid checkout does not burn a limited coupon. Idempotent: the delete
     * finds nothing the second time and the counter is left alone.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(UUID orderId) {
        UUID couponId = jdbc.sql("DELETE FROM coupon_redemptions WHERE order_id = :order RETURNING coupon_id")
                .param("order", orderId)
                .query(UUID.class)
                .optional()
                .orElse(null);
        if (couponId == null) {
            return;
        }
        jdbc.sql("""
                UPDATE coupons SET redeemed_count = redeemed_count - 1, updated_at = now()
                WHERE id = :id AND redeemed_count > 0
                """).param("id", couponId).update();
        log.info("Released coupon redemption held by order {}", orderId);
    }

    // -- admin ---------------------------------------------------------------

    @Transactional
    public CouponResponse create(CreateCouponRequest request) {
        String code = Coupon.normalise(request.code());
        if ((request.percentOff() == null) == (request.amountOffPaise() == null)) {
            throw new BadRequestException("Give exactly one of percentOff or amountOffPaise");
        }
        if (coupons.existsByCode(code)) {
            throw new ConflictException("Coupon " + code + " already exists");
        }
        Instant validFrom = request.validFrom() == null ? clock.instant() : request.validFrom();
        if (request.validUntil() != null && !request.validUntil().isAfter(validFrom)) {
            throw new BadRequestException("validUntil must be after validFrom");
        }
        Set<String> packageCodes = request.packageCodes() == null ? Set.of() : new HashSet<>(request.packageCodes());
        for (String packageCode : packageCodes) {
            if (packages.findByCodeAndActiveTrue(packageCode).isEmpty()) {
                throw new BadRequestException("Unknown package " + packageCode);
            }
        }
        Coupon coupon = coupons.save(new Coupon(code, request.description(), request.percentOff(),
                request.amountOffPaise(), request.maxRedemptions(), request.perUserLimit(), validFrom,
                request.validUntil(), packageCodes));
        log.info("Created coupon {}", coupon.getCode());
        return CouponResponse.from(coupon);
    }

    @Transactional(readOnly = true)
    public PageResponse<CouponResponse> list(Pageable pageable) {
        return PageResponse.from(coupons.findAllByOrderByCreatedAtDesc(pageable), CouponResponse::from);
    }

    @Transactional
    public CouponResponse deactivate(UUID id) {
        Coupon coupon = coupons.findById(id)
                .orElseThrow(() -> com.nivas.common.exception.NotFoundException.of("Coupon", id));
        coupon.deactivate();
        return CouponResponse.from(coupon);
    }
}
