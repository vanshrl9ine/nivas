package com.nivas.catalog;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The public RERA id rule (DEC-82 as amended by DEC-82a), shared by a listing's
 * {@code reraId} and an agent's RERA number, and the same as the website's
 * {@code publicReraId} ({@code src/lib/seo/redact.ts}). The value is first
 * normalised as the website does (NFKC, format characters such as zero-width
 * spaces removed, every decimal digit mapped to ASCII), trimmed, and then:
 * <ul>
 * <li>5 to 40 characters of letters, digits, '/', '-' and spaces;
 * <li>at least one letter and at least one digit;
 * <li>refused when any stretch of neighbouring digit groups (within a run of
 * digits, '/', '-' and spaces, across any number of separators) joins into 10
 * to 13 digits that are an Indian mobile number,
 * {@code ^(?:0|91)?[6-9][0-9]{9}$}.
 * </ul>
 * So MahaRERA {@code P51800012345} and Karnataka
 * {@code PRM/KA/RERA/1251/309/PR/171014/000287} are accepted, while
 * {@code RERA 98765 43210}, {@code RERA 1 98765 43210} and
 * {@code +91 9876543210} are not: a phone number in the field is never
 * published.
 */
public final class ReraIds {

    public static final String MESSAGE = "Enter the RERA registration number: 5 to 40 letters, digits, '/', '-' or "
            + "spaces, with at least one letter and one digit, and no phone number";

    private static final Pattern FORMAT = Pattern.compile("\\p{Cf}");
    private static final Pattern SHAPE = Pattern.compile("[\\p{L}0-9/\\- ]+");
    private static final Pattern LETTER = Pattern.compile("\\p{L}");
    private static final Pattern DIGIT = Pattern.compile("[0-9]");
    private static final Pattern SEGMENT = Pattern.compile("[0-9/\\- ]+");
    private static final Pattern GROUP = Pattern.compile("[0-9]+");
    private static final Pattern MOBILE = Pattern.compile("(?:0|91)?[6-9][0-9]{9}");

    private ReraIds() {
    }

    /** @return the id as it is stored and shown, or null when it does not pass the rule */
    public static String publicValue(String value) {
        if (value == null) {
            return null;
        }
        String text = normalise(value).trim();
        if (text.length() < 5 || text.length() > 40 || !SHAPE.matcher(text).matches()
                || !LETTER.matcher(text).find() || !DIGIT.matcher(text).find() || spellsMobile(text)) {
            return null;
        }
        return text;
    }

    public static boolean isValid(String value) {
        return publicValue(value) != null;
    }

    /** NFKC, format characters removed, every decimal digit as ASCII. */
    static String normalise(String value) {
        String folded = FORMAT.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)).replaceAll("");
        StringBuilder out = new StringBuilder(folded.length());
        folded.codePoints().forEach(cp -> {
            if (Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER && (cp < '0' || cp > '9')) {
                out.append((char) ('0' + Character.digit(cp, 10)));
            } else {
                out.appendCodePoint(cp);
            }
        });
        return out.toString();
    }

    /** Every contiguous stretch of digit groups in each digit-and-separator run, joined. */
    static boolean spellsMobile(String text) {
        Matcher segments = SEGMENT.matcher(text);
        while (segments.find()) {
            List<String> groups = new ArrayList<>();
            Matcher group = GROUP.matcher(segments.group());
            while (group.find()) {
                groups.add(group.group());
            }
            for (int from = 0; from < groups.size(); from++) {
                StringBuilder digits = new StringBuilder();
                for (int to = from; to < groups.size() && digits.length() < 13; to++) {
                    digits.append(groups.get(to));
                    if (digits.length() >= 10 && digits.length() <= 13 && MOBILE.matcher(digits).matches()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
