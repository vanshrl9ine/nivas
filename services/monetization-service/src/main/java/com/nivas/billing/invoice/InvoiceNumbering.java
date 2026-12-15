package com.nivas.billing.invoice;

import java.time.LocalDate;
import java.time.Month;

/**
 * The shape of an invoice number: {@code NIV/2026-27/000123}.
 *
 * <p>India's financial year runs 1 April to 31 March and invoice serials restart
 * with each one, so the year is part of the number. The serial is zero-padded
 * to six digits for sorting and readability; a year with more than 999,999
 * invoices simply gets a longer number rather than wrapping.
 */
public final class InvoiceNumbering {

    private InvoiceNumbering() {
    }

    /** {@code 2026-27} for any date from 1 April 2026 to 31 March 2027. */
    public static String financialYear(LocalDate date) {
        int startYear = date.getMonthValue() >= Month.APRIL.getValue() ? date.getYear() : date.getYear() - 1;
        return "%d-%02d".formatted(startYear, (startYear + 1) % 100);
    }

    public static String format(String prefix, String financialYear, long sequence) {
        if (sequence <= 0) {
            throw new IllegalArgumentException("Invoice serials start at 1");
        }
        return "%s/%s/%06d".formatted(prefix, financialYear, sequence);
    }
}
