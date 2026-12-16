package com.nivas.billing.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CouponMathTest {

    @Test
    void percentageRoundsHalfUpToThePaisa() {
        // ₹999 at 15% off is ₹149.85 exactly.
        assertThat(CouponMath.discount(99_900, 15, null)).isEqualTo(14_985);
        // ₹2.99 at 50% off is 149.5 paise, rounded up to 150.
        assertThat(CouponMath.discount(299, 50, null)).isEqualTo(150);
        // 149.4 paise rounds down.
        assertThat(CouponMath.discount(747, 20, null)).isEqualTo(149);
    }

    @Test
    void fixedAmountIsTakenAsIs() {
        assertThat(CouponMath.discount(99_900, null, 20_000L)).isEqualTo(20_000);
    }

    @Test
    void neverLeavesLessThanTheMinimumCharge() {
        assertThat(CouponMath.discount(99_900, 100, null)).isEqualTo(99_800);
        assertThat(CouponMath.discount(99_900, null, 500_000L)).isEqualTo(99_800);
        assertThat(99_900 - CouponMath.discount(99_900, 100, null)).isEqualTo(CouponMath.MINIMUM_CHARGE_PAISE);
    }

    @Test
    void somethingAlreadyAtTheMinimumGetsNoDiscount() {
        assertThat(CouponMath.discount(100, 50, null)).isZero();
        assertThat(CouponMath.discount(50, null, 10L)).isZero();
    }

    @Test
    void discountIsNeverNegativeNorAboveThePrice() {
        for (long price = 0; price <= 5_000; price += 7) {
            for (int percent = 1; percent <= 100; percent++) {
                long discount = CouponMath.discount(price, percent, null);
                assertThat(discount).isBetween(0L, Math.max(0, price - CouponMath.MINIMUM_CHARGE_PAISE));
            }
        }
    }

    @Test
    void aCouponIsEitherPercentOrAmount() {
        assertThatThrownBy(() -> CouponMath.discount(1_000, 10, 100L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CouponMath.discount(1_000, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CouponMath.discount(1_000, 0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CouponMath.discount(1_000, 101, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CouponMath.discount(1_000, null, 0L)).isInstanceOf(IllegalArgumentException.class);
    }
}
