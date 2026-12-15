package com.nivas.billing.coupon;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public final class CouponDtos {

    private CouponDtos() {
    }

    public record CreateCouponRequest(
            @NotBlank @Size(max = 32) @Pattern(regexp = "[A-Za-z0-9_-]+") String code,
            @Size(max = 200) String description,
            @Min(1) @Max(100) Integer percentOff,
            @Positive Long amountOffPaise,
            @Positive Integer maxRedemptions,
            @Positive Integer perUserLimit,
            Instant validFrom,
            Instant validUntil,
            /** Empty or absent: every paid package. */
            Set<String> packageCodes) {
    }

    public record CouponResponse(
            UUID id,
            String code,
            String description,
            Short percentOff,
            Long amountOffPaise,
            Integer maxRedemptions,
            Integer perUserLimit,
            int redeemedCount,
            Instant validFrom,
            Instant validUntil,
            boolean active,
            Set<String> packageCodes) {

        public static CouponResponse from(Coupon coupon) {
            return new CouponResponse(coupon.getId(), coupon.getCode(), coupon.getDescription(),
                    coupon.getPercentOff(), coupon.getAmountOffPaise(), coupon.getMaxRedemptions(),
                    coupon.getPerUserLimit(), coupon.getRedeemedCount(), coupon.getValidFrom(),
                    coupon.getValidUntil(), coupon.isActive(), Set.copyOf(coupon.getPackageCodes()));
        }
    }
}
