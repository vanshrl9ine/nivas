package com.nivas.billing.creditnote;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The pro-rata share a released placement is credited (BE2-04). */
class CreditNoteAmountTest {

    @Test
    void aPlacementNotStartedIsCreditedInFull() {
        assertThat(CreditNoteService.amount(149_900, 30, 30, 1)).isEqualTo(149_900);
    }

    @Test
    void theUnusedDaysAreCreditedRoundedDownToThePaisa() {
        // 1,499.00 for 30 days, 11 left: 549.633… → 549.63
        assertThat(CreditNoteService.amount(149_900, 11, 30, 1)).isEqualTo(54_963);
    }

    @Test
    void anOrderBookingSeveralSlotsSharesItsAmountEqually() {
        // An audience maximizer of 7 slots, one released with 10 of 30 days left.
        assertThat(CreditNoteService.amount(2_099_900, 10, 30, 7)).isEqualTo(99_995);
    }

    @Test
    void nothingIsCreditedForNothing() {
        assertThat(CreditNoteService.amount(0, 10, 30, 1)).isZero();
        assertThat(CreditNoteService.amount(149_900, 0, 30, 1)).isZero();
        assertThat(CreditNoteService.amount(149_900, 10, 0, 1)).isZero();
        assertThat(CreditNoteService.amount(149_900, 10, 30, 0)).isZero();
    }

    @Test
    void neverMoreThanTheShare() {
        assertThat(CreditNoteService.amount(149_900, 45, 30, 1)).isEqualTo(149_900);
    }
}
