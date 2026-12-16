package com.nivas.profile;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Agent RERA registration numbers (F-30, BE3-16): a format check per state where
 * the format is known, otherwise the shared RERA shape listing-service applies
 * to every RERA id it shows (DEC-82, DEC-82a), capped at 50 characters.
 *
 * <p>Nothing here proves a number is real; moderators check by hand on report.
 * The point is to refuse what is plainly not a registration number, above all a
 * phone number pasted into the field, since the value is shown publicly.
 */
public final class ReraNumbers {

    static final int MAX_LENGTH = 50;

    /**
     * DEC-82 and DEC-82a, the rule listing-service and the web apply to every RERA id
     * they show: letters, digits, '/', '-' and spaces, 5–40 characters, at least one
     * letter and one digit; {@link #hidesAMobile} must also be false.
     */
    static final Pattern SHAPE = Pattern.compile("^(?=.*[A-Z])(?=.*[0-9])[A-Z0-9/ -]{5,40}$");

    private static final Pattern DIGIT_GROUP = Pattern.compile("[0-9]+");
    private static final Pattern INDIAN_MOBILE = Pattern.compile("^(?:0|91)?[6-9][0-9]{9}$");

    /** Agent registration formats known per state; keyed by the lower-case state name and its code. */
    static final Map<String, Pattern> BY_STATE = Map.of(
            // MahaRERA agent registration: A51 + 9 digits, e.g. A51800012345.
            "maharashtra", Pattern.compile("^A5[0-9]{10}$"),
            "mh", Pattern.compile("^A5[0-9]{10}$"),
            // Karnataka RERA agent: PRM/KA/RERA/1251/309/AG/180523/001234.
            "karnataka", Pattern.compile("^PRM/KA/RERA/[0-9]{4}/[0-9]{3}/AG/[0-9]{6}/[0-9]{1,6}$"),
            "ka", Pattern.compile("^PRM/KA/RERA/[0-9]{4}/[0-9]{3}/AG/[0-9]{6}/[0-9]{1,6}$"));

    private ReraNumbers() {
    }

    /**
     * @return the number as stored (trimmed, upper case), or empty when it is not
     *         acceptable for {@code state}
     */
    public static Optional<String> normalise(String number, String state) {
        if (number == null) {
            return Optional.empty();
        }
        String value = number.strip().toUpperCase(Locale.ROOT);
        if (value.isEmpty() || value.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        Pattern known = state == null ? null : BY_STATE.get(state.strip().toLowerCase(Locale.ROOT));
        if (known != null) {
            return known.matcher(value).matches() ? Optional.of(value) : Optional.empty();
        }
        return SHAPE.matcher(value).matches() && !hidesAMobile(value) ? Optional.of(value) : Optional.empty();
    }

    /**
     * DEC-82a (1): true when some stretch of neighbouring digit groups, joined across any
     * separators but not across letters, reads as an Indian mobile number (10–13 digits).
     */
    static boolean hidesAMobile(String value) {
        java.util.List<String> groups = new java.util.ArrayList<>();
        java.util.regex.Matcher m = DIGIT_GROUP.matcher(value);
        int lastEnd = -1;
        while (m.find()) {
            boolean joined = lastEnd >= 0 && value.substring(lastEnd, m.start()).chars().noneMatch(Character::isLetter);
            if (!joined) {
                if (stretchIsMobile(groups)) {
                    return true;
                }
                groups.clear();
            }
            groups.add(m.group());
            lastEnd = m.end();
        }
        return stretchIsMobile(groups);
    }

    private static boolean stretchIsMobile(java.util.List<String> groups) {
        for (int from = 0; from < groups.size(); from++) {
            StringBuilder digits = new StringBuilder();
            for (int to = from; to < groups.size() && digits.length() <= 13; to++) {
                digits.append(groups.get(to));
                if (digits.length() >= 10 && digits.length() <= 13 && INDIAN_MOBILE.matcher(digits).matches()) {
                    return true;
                }
            }
        }
        return false;
    }
}
