package com.nivas.billing.invoice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.nivas.billing.invoice.GstBreakdown.SupplyType;

class GstBreakdownTest {

    @Test
    void splitsAnInclusivePriceIntoTaxableAndEqualHalves() {
        // ₹1,180.00 inclusive of 18% is exactly ₹1,000 + ₹90 + ₹90.
        GstBreakdown gst = GstBreakdown.inclusive(118_000, 18, true);

        assertThat(gst.taxablePaise()).isEqualTo(100_000);
        assertThat(gst.cgstPaise()).isEqualTo(9_000);
        assertThat(gst.sgstPaise()).isEqualTo(9_000);
        assertThat(gst.igstPaise()).isZero();
        assertThat(gst.supplyType()).isEqualTo(SupplyType.INTRA);
    }

    @Test
    void roundsTheTaxableValueHalfUpAndGivesTheOddPaisaToCgst() {
        // ₹999.00 / 1.18 = 846.6101...; taxable 84,661 paise, tax 15,239 paise (odd).
        GstBreakdown gst = GstBreakdown.inclusive(99_900, 18, true);

        assertThat(gst.taxablePaise()).isEqualTo(84_661);
        assertThat(gst.taxPaise()).isEqualTo(15_239);
        assertThat(gst.cgstPaise()).isEqualTo(7_620);
        assertThat(gst.sgstPaise()).isEqualTo(7_619);
        assertThat(gst.taxablePaise() + gst.cgstPaise() + gst.sgstPaise()).isEqualTo(99_900);
    }

    @Test
    void anotherStateIsChargedIntegratedGstOnly() {
        GstBreakdown gst = GstBreakdown.inclusive(99_900, 18, false);

        assertThat(gst.supplyType()).isEqualTo(SupplyType.INTER);
        assertThat(gst.cgstPaise()).isZero();
        assertThat(gst.sgstPaise()).isZero();
        assertThat(gst.igstPaise()).isEqualTo(15_239);
        assertThat(gst.taxablePaise() + gst.igstPaise()).isEqualTo(99_900);
    }

    /**
     * The property that matters: whatever the amount, the lines add back up to
     * what the buyer paid, to the paisa, in both supply types. Checked for every
     * amount from 1 paisa to ₹200 rather than a handful of hand-picked ones.
     */
    @Test
    void partsAlwaysSumToTheTotalExactly() {
        for (long total = 0; total <= 20_000; total++) {
            for (boolean sameState : new boolean[] { true, false }) {
                GstBreakdown gst = GstBreakdown.inclusive(total, 18, sameState);
                assertThat(gst.taxablePaise() + gst.cgstPaise() + gst.sgstPaise() + gst.igstPaise())
                        .as("total %d sameState %s", total, sameState)
                        .isEqualTo(total);
                assertThat(Math.abs(gst.cgstPaise() - gst.sgstPaise())).isLessThanOrEqualTo(1);
                assertThat(gst.taxPaise()).isNotNegative();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = { 29_900, 49_900, 79_900, 349_900, 2_499_900 })
    void cataloguePricesAreWithinHalfAPaisaOfTheExactTaxableValue(long total) {
        GstBreakdown gst = GstBreakdown.inclusive(total, 18, true);
        double exact = total / 1.18;
        assertThat(Math.abs(gst.taxablePaise() - exact)).isLessThanOrEqualTo(0.5);
    }

    @Test
    void aZeroRateHasNoTax() {
        GstBreakdown gst = GstBreakdown.inclusive(12_345, 0, true);
        assertThat(gst.taxablePaise()).isEqualTo(12_345);
        assertThat(gst.taxPaise()).isZero();
    }

    @Test
    void refusesNegativeTotals() {
        assertThatThrownBy(() -> GstBreakdown.inclusive(-1, 18, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
