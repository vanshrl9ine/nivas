package com.nivas.billing.coupon;

import java.time.Instant;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.nivas.common.AuditableEntity;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

/**
 * A discount code.
 *
 * <p>{@code redeemedCount} is never incremented through this entity. Redemption
 * is a single conditional UPDATE in {@link CouponService}, because read-check-
 * write through an entity is exactly the race that hands out a sixth use of a
 * five-use coupon. The field is mapped read-only for display.
 */
@Entity
@Table(name = "coupons")
public class Coupon extends AuditableEntity {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "code", nullable = false, updatable = false, length = 32)
    private String code;

    @Column(name = "description", length = 200)
    private String description;

    @Column(name = "percent_off")
    private Short percentOff;

    @Column(name = "amount_off_paise")
    private Long amountOffPaise;

    @Column(name = "max_redemptions")
    private Integer maxRedemptions;

    @Column(name = "per_user_limit")
    private Integer perUserLimit;

    @Column(name = "redeemed_count", nullable = false, insertable = false, updatable = false)
    private int redeemedCount;

    @Column(name = "valid_from", nullable = false)
    private Instant validFrom;

    @Column(name = "valid_until")
    private Instant validUntil;

    @Column(name = "active", nullable = false)
    private boolean active = true;

    /** Empty means every paid package. */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "coupon_packages", joinColumns = @JoinColumn(name = "coupon_id"))
    @Column(name = "package_code", nullable = false, length = 48)
    private Set<String> packageCodes = new HashSet<>();

    protected Coupon() {
    }

    public Coupon(String code, String description, Integer percentOff, Long amountOffPaise,
            Integer maxRedemptions, Integer perUserLimit, Instant validFrom, Instant validUntil,
            Set<String> packageCodes) {
        this.code = normalise(code);
        this.description = description;
        this.percentOff = percentOff == null ? null : percentOff.shortValue();
        this.amountOffPaise = amountOffPaise;
        this.maxRedemptions = maxRedemptions;
        this.perUserLimit = perUserLimit;
        this.validFrom = validFrom;
        this.validUntil = validUntil;
        if (packageCodes != null) {
            this.packageCodes = new HashSet<>(packageCodes);
        }
    }

    public static String normalise(String code) {
        return code == null ? null : code.trim().toUpperCase();
    }

    public boolean isValidAt(Instant now) {
        return active && !now.isBefore(validFrom) && (validUntil == null || now.isBefore(validUntil));
    }

    public boolean appliesTo(String packageCode) {
        return packageCodes.isEmpty() || packageCodes.contains(packageCode);
    }

    public long discountFor(long pricePaise) {
        return CouponMath.discount(pricePaise, percentOff == null ? null : percentOff.intValue(), amountOffPaise);
    }

    public void deactivate() {
        this.active = false;
    }

    public UUID getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public String getDescription() {
        return description;
    }

    public Short getPercentOff() {
        return percentOff;
    }

    public Long getAmountOffPaise() {
        return amountOffPaise;
    }

    public Integer getMaxRedemptions() {
        return maxRedemptions;
    }

    public Integer getPerUserLimit() {
        return perUserLimit;
    }

    public int getRedeemedCount() {
        return redeemedCount;
    }

    public Instant getValidFrom() {
        return validFrom;
    }

    public Instant getValidUntil() {
        return validUntil;
    }

    public boolean isActive() {
        return active;
    }

    public Set<String> getPackageCodes() {
        return packageCodes;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Coupon coupon) || id == null) {
            return false;
        }
        return id.equals(coupon.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
