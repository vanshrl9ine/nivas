package com.nivas.billing.coupon;

/**
 * What a coupon takes off a price, in paise.
 *
 * <p>Kept free of entities so the arithmetic can be tested exhaustively. Two
 * rules: a percentage rounds half-up to the paisa (₹999 at 15% off is
 * ₹149.85 off, not ₹149), and no discount may bring the price below
 * {@link #MINIMUM_CHARGE_PAISE} — a zero-rupee order cannot be sent to a
 * payment provider, and a 100%-off coupon on a paid plan is a grant, which
 * belongs in an admin tool rather than in checkout.
 */
public final class CouponMath {

    /** ₹1. Payment providers reject orders below this. */
    public static final long MINIMUM_CHARGE_PAISE = 100;

    private CouponMath() {
    }

    /**
     * @param percentOff     1..100, or null when the coupon is a fixed amount
     * @param amountOffPaise positive, or null when the coupon is a percentage
     * @return the discount actually applied, never more than leaves the minimum charge
     */
    public static long discount(long pricePaise, Integer percentOff, Long amountOffPaise) {
        if ((percentOff == null) == (amountOffPaise == null)) {
            throw new IllegalArgumentException("A coupon is either a percentage or an amount, not both or neither");
        }
        if (pricePaise <= MINIMUM_CHARGE_PAISE) {
            return 0;
        }
        long raw;
        if (percentOff != null) {
            if (percentOff < 1 || percentOff > 100) {
                throw new IllegalArgumentException("percentOff must be between 1 and 100");
            }
            raw = (pricePaise * percentOff + 50) / 100;
        } else {
            if (amountOffPaise <= 0) {
                throw new IllegalArgumentException("amountOffPaise must be positive");
            }
            raw = amountOffPaise;
        }
        return Math.min(raw, pricePaise - MINIMUM_CHARGE_PAISE);
    }
}
