package com.nivas.billing.invoice;

/**
 * How a GST-inclusive total splits into taxable value and tax, in paise.
 *
 * <p>Invariant: {@code totalPaise == taxablePaise + cgstPaise + sgstPaise + igstPaise},
 * exactly. Each part is rounded once and the last part is taken as the
 * remainder, so rounding can never make the lines disagree with the total the
 * buyer was actually charged.
 */
public record GstBreakdown(
        long totalPaise,
        long taxablePaise,
        long cgstPaise,
        long sgstPaise,
        long igstPaise,
        int ratePercent,
        SupplyType supplyType) {

    /** Same state: central + state GST. Different state: integrated GST. */
    public enum SupplyType {
        INTRA,
        INTER
    }

    public long taxPaise() {
        return cgstPaise + sgstPaise + igstPaise;
    }

    /**
     * Splits a GST-inclusive total.
     *
     * <p>Taxable value is {@code total × 100 / (100 + rate)} rounded half-up to
     * the paisa, and the tax is whatever is left. For an intra-state supply
     * that tax is halved into CGST and SGST; when it is an odd number of paise
     * the extra paisa goes to CGST, so the two halves still sum to the tax.
     */
    public static GstBreakdown inclusive(long totalPaise, int ratePercent, boolean sameState) {
        if (totalPaise < 0) {
            throw new IllegalArgumentException("A total cannot be negative");
        }
        if (ratePercent < 0) {
            throw new IllegalArgumentException("A GST rate cannot be negative");
        }
        // Integer half-up division: (a + b/2) / b. Paise totals are far below
        // the range where the multiplication could overflow a long.
        long divisor = 100L + ratePercent;
        long taxable = (totalPaise * 100L + divisor / 2) / divisor;
        long tax = totalPaise - taxable;

        if (sameState) {
            long cgst = (tax + 1) / 2;
            long sgst = tax - cgst;
            return new GstBreakdown(totalPaise, taxable, cgst, sgst, 0, ratePercent, SupplyType.INTRA);
        }
        return new GstBreakdown(totalPaise, taxable, 0, 0, tax, ratePercent, SupplyType.INTER);
    }
}
