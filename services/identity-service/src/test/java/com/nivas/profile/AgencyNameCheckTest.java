package com.nivas.profile;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** RC-BE-SECURITY-3 (DEC-115 f): the old split-digit-run check, on top of the shared detector. */
class AgencyNameCheckTest {

    @Test
    void aRunOfNineOrMoreDigitsInGroupsIsRefused() {
        assertThat(AccountService.splitDigitRun("Sharma Realty 987 - 654 - 3210")).isTrue();
        assertThat(AccountService.splitDigitRun("1800 123 4567")).isTrue();
        assertThat(AccountService.splitDigitRun("Call (022) 2345 6789")).isTrue();
        assertThat(AccountService.splitDigitRun("Mehta 98.765.43210")).isTrue();
    }

    @Test
    void namesReferenceNumbersAndYearsPass() {
        assertThat(AccountService.splitDigitRun("Mehta Realty")).isFalse();
        // W3-QA1-BE3-4: an unbroken reference number is not a phone.
        assertThat(AccountService.splitDigitRun("UAT qa1 Realty 202612170044")).isFalse();
        assertThat(AccountService.splitDigitRun("Sai Estates 1998 - 2024")).isFalse();
        assertThat(AccountService.splitDigitRun("Plot 12, Sector 21")).isFalse();
    }
}
