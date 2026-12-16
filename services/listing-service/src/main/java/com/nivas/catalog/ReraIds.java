package com.nivas.catalog;

import java.util.regex.Pattern;

/**
 * The shape of a RERA registration number, for a project ({@code reraId}) or an
 * agent: letters, digits, '/' and '-', 5 to 40 characters, at least one letter
 * and no run of 10 or more digits (wave-2 privacy gate). Real numbers such as
 * {@code PRM/KA/RERA/1251/309/PR/180209/001539} or {@code UPRERAPRJ12345} fit;
 * free text such as "call 9876543210" does not, so a phone number or an email
 * can never be published as one.
 *
 * <p>One exception: Maharashtra's MahaRERA numbers are a P (project) or A
 * (agent) followed by exactly 11 digits ({@code P51800012345}). They are
 * accepted as a whole value only, so an under-construction sale in Maharashtra,
 * where the RERA id is required, can still be listed.
 */
public final class ReraIds {

    /** For {@code @Pattern}, which matches the whole value. */
    public static final String PATTERN = "(?=.*[A-Za-z])(?!.*[0-9]{10})[A-Za-z0-9/-]{5,40}|[PA][0-9]{11}";

    /** {@link #PATTERN}, or nothing at all (a blank value is stored as no RERA id). */
    public static final String OPTIONAL_PATTERN = "\\s*|" + PATTERN;

    public static final String MESSAGE =
            "must be a RERA registration number: 5 to 40 letters, digits, '/' or '-'";

    private static final Pattern COMPILED = Pattern.compile(PATTERN);

    private ReraIds() {
    }

    public static boolean isValid(String value) {
        return value != null && COMPILED.matcher(value).matches();
    }
}
