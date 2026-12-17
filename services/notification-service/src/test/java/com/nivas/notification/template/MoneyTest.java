package com.nivas.notification.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

/** PM-SELLER-06: rupees as an Indian reader writes them. */
class MoneyTest {

    @Test
    void groupsTheIndianWayAndDropsZeroPaise() {
        assertThat(Money.format(new BigDecimal("3499.00"), "INR")).isEqualTo("₹3,499");
        assertThat(Money.format(new BigDecimal("125000.50"), "INR")).isEqualTo("₹1,25,000.50");
        assertThat(Money.format(new BigDecimal("499"), null)).isEqualTo("₹499");
        assertThat(Money.format(new BigDecimal("12345678.9"), "inr")).isEqualTo("₹1,23,45,678.90");
        assertThat(Money.format(new BigDecimal("1000"), "INR")).isEqualTo("₹1,000");
        assertThat(Money.format(new BigDecimal("0.05"), "INR")).isEqualTo("₹0.05");
        assertThat(Money.format(new BigDecimal("12.5"), "USD")).isEqualTo("USD 12.50");
    }

    @Test
    void readsPaiseFirstThenRupeesAndIgnoresJunk() {
        assertThat(Money.rupees("349900", "1.00")).contains(new BigDecimal("3499.00"));
        assertThat(Money.rupees(null, "3499.00")).contains(new BigDecimal("3499.00"));
        assertThat(Money.rupees(" ", "abc")).isEmpty();
        assertThat(Money.rupees(null, null)).isEmpty();
    }

    @Test
    void groupsDigits() {
        assertThat(Money.group("1")).isEqualTo("1");
        assertThat(Money.group("123")).isEqualTo("123");
        assertThat(Money.group("1234")).isEqualTo("1,234");
        assertThat(Money.group("123456")).isEqualTo("1,23,456");
        assertThat(Money.group("1234567")).isEqualTo("12,34,567");
    }
}
