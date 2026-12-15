package com.nivas.billing.invoice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InvoiceNumberingTest {

    @ParameterizedTest
    @CsvSource({
            "2026-03-31, 2025-26",
            "2026-04-01, 2026-27",
            "2026-12-15, 2026-27",
            "2027-01-01, 2026-27",
            "2027-03-31, 2026-27",
            "2027-04-01, 2027-28",
            // The two-digit suffix must wrap at the century, not print "100".
            "2099-06-01, 2099-00",
            "2000-02-29, 1999-00",
    })
    void financialYearRunsAprilToMarch(LocalDate date, String expected) {
        assertThat(InvoiceNumbering.financialYear(date)).isEqualTo(expected);
    }

    @Test
    void formatsWithAZeroPaddedSerial() {
        assertThat(InvoiceNumbering.format("NIV", "2026-27", 123)).isEqualTo("NIV/2026-27/000123");
        assertThat(InvoiceNumbering.format("NIV", "2026-27", 1)).isEqualTo("NIV/2026-27/000001");
    }

    @Test
    void aVeryBusyYearGetsALongerNumberRatherThanWrapping() {
        assertThat(InvoiceNumbering.format("NIV", "2026-27", 1_234_567)).isEqualTo("NIV/2026-27/1234567");
    }

    @Test
    void serialsStartAtOne() {
        assertThatThrownBy(() -> InvoiceNumbering.format("NIV", "2026-27", 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stateComparisonIgnoresCaseAndSpacing() {
        assertThat(InvoiceService.sameState("Karnataka", "  karnataka ")).isTrue();
        assertThat(InvoiceService.sameState("Tamil Nadu", "tamil  nadu")).isTrue();
        assertThat(InvoiceService.sameState("Karnataka", "Maharashtra")).isFalse();
    }
}
