package com.nivas.notification.caps;

import java.util.Optional;

/** Indian mobile numbers, as SMS (DLT) and WhatsApp to India both need them. */
public final class IndianMobile {

    private IndianMobile() {
    }

    /**
     * {@code +91} and ten digits starting 6-9, from any common spelling
     * ("98765 43210", "09876543210", "+91-98765-43210"); empty for anything else.
     */
    public static Optional<String> toE164(String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        String digits = trimmed.replaceAll("[^0-9]", "").replaceFirst("^0+", "");
        // With a '+' the country code is written out; only without one may ten digits be local.
        if (digits.length() == 10 && !trimmed.startsWith("+")) {
            digits = "91" + digits;
        }
        return digits.matches("91[6-9][0-9]{9}") ? Optional.of("+" + digits) : Optional.empty();
    }
}
