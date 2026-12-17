package com.nivas.notification.template;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/**
 * Amounts as an Indian reader writes them (PM-SELLER-06): {@code ₹3,499},
 * {@code ₹1,25,000.50}. Indian grouping (the last three digits, then pairs),
 * and no {@code .00} on a whole amount.
 */
final class Money {

    private Money() {
    }

    /**
     * The amount from {@code amountPaise} (whole paise) when given, else from
     * {@code amount} (rupees, e.g. {@code 3499.00}); empty when neither is a
     * usable number.
     */
    static Optional<BigDecimal> rupees(String amountPaise, String amount) {
        try {
            if (amountPaise != null && !amountPaise.isBlank()) {
                return Optional.of(new BigDecimal(amountPaise.strip()).movePointLeft(2));
            }
            if (amount != null && !amount.isBlank()) {
                return Optional.of(new BigDecimal(amount.strip()));
            }
        } catch (NumberFormatException ex) {
            // Not a number: say nothing rather than something wrong.
        }
        return Optional.empty();
    }

    /** {@code ₹} and the Indian-grouped amount; other currencies keep their code, e.g. {@code USD 12.50}. */
    static String format(BigDecimal amount, String currency) {
        BigDecimal value = amount.setScale(2, RoundingMode.HALF_UP);
        boolean negative = value.signum() < 0;
        value = value.abs();
        String digits = value.toBigInteger().toString();
        int paise = value.remainder(BigDecimal.ONE).movePointRight(2).intValue();
        String grouped = group(digits) + (paise == 0 ? "" : "." + String.format("%02d", paise));
        String sign = negative ? "-" : "";
        if (currency == null || currency.isBlank() || "INR".equalsIgnoreCase(currency.strip())) {
            return sign + "₹" + grouped;
        }
        return sign + currency.strip().toUpperCase(java.util.Locale.ROOT) + " " + grouped;
    }

    /** 1234567 → 12,34,567. */
    static String group(String digits) {
        if (digits.length() <= 3) {
            return digits;
        }
        String last = digits.substring(digits.length() - 3);
        String rest = digits.substring(0, digits.length() - 3);
        StringBuilder out = new StringBuilder();
        int first = rest.length() % 2;
        if (first > 0) {
            out.append(rest, 0, first);
        }
        for (int i = first; i < rest.length(); i += 2) {
            if (!out.isEmpty()) {
                out.append(',');
            }
            out.append(rest, i, i + 2);
        }
        return out.append(',').append(last).toString();
    }
}
