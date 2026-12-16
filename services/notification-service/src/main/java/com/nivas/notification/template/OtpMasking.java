package com.nivas.notification.template;

import java.util.Map;

/**
 * Keeps one-time codes out of logs.
 *
 * <p>The logging providers stand in for a real SMS gateway, so the rendered
 * message would otherwise be written to the log — and logs are shipped,
 * retained and read by far more people than should be able to sign in as a
 * user. The code is replaced wherever it appears in the text.
 */
public final class OtpMasking {

    public static final String MASK = "******";

    private OtpMasking() {
    }

    /** {@code text} with every occurrence of the {@code code} and {@code token} parameters masked. */
    public static String mask(String text, Map<String, String> params) {
        if (text == null || params == null) {
            return text;
        }
        String masked = text;
        for (String secret : SECRET_PARAMS) {
            String value = params.get(secret);
            if (value != null && !value.isBlank()) {
                masked = masked.replace(value, MASK);
            }
        }
        return masked;
    }

    /**
     * {@code text} with the buyer details a seller's lead alert carries
     * ({@link #PERSONAL_PARAMS}) masked. Always applied to logged text, whatever
     * {@code log-otp-codes} says: unlike a code, nobody needs them in a log.
     */
    public static String maskPersonal(String text, Map<String, String> params) {
        if (text == null || params == null) {
            return text;
        }
        String masked = text;
        for (String personal : PERSONAL_PARAMS) {
            String value = params.get(personal);
            if (value != null && !value.isBlank()) {
                masked = masked.replace(value.strip(), MASK);
            }
        }
        return masked;
    }

    /** Parameters that identify a person: the buyer's name, phone and message in a lead alert. */
    static final java.util.List<String> PERSONAL_PARAMS = java.util.List.of("leadName", "leadPhone", "message");

    /** Parameters whose values are secrets: one-time codes and password-reset link tokens. */
    static final java.util.List<String> SECRET_PARAMS = java.util.List.of("code", "token");

    /**
     * A phone number or email recognisable to whoever is debugging, but not
     * harvestable from the log: the last three characters of a number, the
     * first character and domain of an email.
     */
    public static String maskAddress(String address) {
        if (address == null || address.isBlank()) {
            return address;
        }
        int at = address.indexOf('@');
        if (at > 0) {
            return address.charAt(0) + "***" + address.substring(at);
        }
        return address.length() <= 3 ? "***" : "***" + address.substring(address.length() - 3);
    }
}
