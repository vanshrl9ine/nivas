package com.nivas.billing.details;

import java.util.regex.Pattern;

import com.nivas.billing.invoice.GstStates;

/**
 * A GST identification number: two-digit state code, the holder's PAN, an
 * entity number, the letter Z and a check character. Checked for format, a
 * known state code and the check character (the base-36 Luhn-style sum GST
 * registration uses), and nothing more: whether it is registered is the GST
 * portal's question, not ours.
 */
public final class Gstin {

    private static final String CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    /** Upper case only: a GSTIN is issued in capitals, and a lower-case one is a typing slip to fix. */
    private static final Pattern FORMAT = Pattern.compile("[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]");

    private Gstin() {
    }

    public static boolean isValid(String gstin) {
        return gstin != null && FORMAT.matcher(gstin).matches() && GstStates.isKnown(gstin.substring(0, 2))
                && checkCharacter(gstin.substring(0, 14)) == gstin.charAt(14);
    }

    /** The state code a valid GSTIN carries. */
    public static String stateCode(String gstin) {
        return gstin.substring(0, 2);
    }

    /** The check character of the first fourteen characters. */
    static char checkCharacter(String first14) {
        int sum = 0;
        for (int i = 0; i < first14.length(); i++) {
            int value = CHARS.indexOf(first14.charAt(i));
            int product = value * (i % 2 == 0 ? 1 : 2);
            sum += product / 36 + product % 36;
        }
        return CHARS.charAt((36 - sum % 36) % 36);
    }
}
