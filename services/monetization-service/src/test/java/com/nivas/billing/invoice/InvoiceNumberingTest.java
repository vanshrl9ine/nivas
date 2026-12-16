package com.nivas.billing.invoice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.nivas.billing.details.BillingDetails;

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
    void stateNamesIgnoreCaseAndSpacing() {
        assertThat(InvoiceService.placeOfSupply(null, "  karnataka ", "29")).isEqualTo("29");
        assertThat(InvoiceService.placeOfSupply(null, "tamil  nadu", "29")).isEqualTo("33");
        assertThat(InvoiceService.placeOfSupply(null, "Maharashtra", "29")).isEqualTo("27");
        assertThat(InvoiceService.placeOfSupply(null, "27", "29")).isEqualTo("27");
        assertThat(InvoiceService.placeOfSupply(null, "Jammu & Kashmir", "29")).isEqualTo("01");
    }

    @Test
    void savedBillingDetailsDecideThePlaceOfSupplyAndTheSellerStateIsTheFallback() {
        BillingDetails pune = new BillingDetails(UUID.randomUUID(), "Kavya Rao Properties", "27ABCDE1234F1Z0",
                "12 FC Road", null, "Pune", "27", "411001");
        assertThat(InvoiceService.placeOfSupply(pune, "Karnataka", "29")).isEqualTo("27");
        assertThat(InvoiceService.placeOfSupply(null, null, "29")).isEqualTo("29");
        assertThat(InvoiceService.placeOfSupply(null, " ", "29")).isEqualTo("29");
        assertThat(pune.addressOneLine()).isEqualTo("12 FC Road, Pune, Maharashtra 411001");
    }
}
