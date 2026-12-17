package com.nivas.savedsearch;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hides contact details in text that came from a seller before it goes into a
 * notification (review B3-W2-2), with the rules of DEC-78 (a), the web's
 * {@code redact.ts}:
 *
 * <ul>
 * <li>normalise first: NFKC, drop format characters (zero-width joiners and
 * the like), every Unicode decimal digit becomes its ASCII digit;</li>
 * <li>a phone is 10 or more digits joined by gaps of at most 4 characters that
 * are not letters, digits or currency signs (so "₹21,000" stays: the currency
 * sign ends a number);</li>
 * <li>an email may be spaced ("ravi @ mail . com") or spelled ("ravi (at) mail
 * [dot] com", "ravi at mail dot com").</li>
 * </ul>
 *
 * <p>Engagement's copy until commons has the shared helper (request to be1,
 * BE1-18); keep the two in step.
 */
public final class ContactRedaction {

    public static final String HIDDEN = "[contact hidden]";

    private static final Pattern DIGIT_RUN = Pattern.compile("[0-9](?:[^\\p{L}\\p{N}\\p{Sc}]{0,4}[0-9])*");
    private static final String LABEL = "[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]*[\\p{L}\\p{N}])?";
    private static final String LOCAL = "[\\p{L}\\p{N}._%+-]+";
    private static final String TLD = "(?:com|in|net|org|co|io|info|biz|me|us|uk|edu|gov)";
    private static final String SPELLED_DOT = "(?:\\s*[(\\[]\\s*dot\\s*[)\\]]\\s*|\\s+dot\\s+)";
    private static final String ANY_DOT = "(?:\\s*\\.\\s*|" + SPELLED_DOT + ")";
    private static final String MARKED_AT = "(?:\\s*@\\s*|\\s*[(\\[]\\s*at\\s*[)\\]]\\s*)";
    private static final Pattern EMAIL = Pattern.compile(
            // user@host.tld, with or without spaces, or with a bracketed (at)
            LOCAL + MARKED_AT + LABEL + "(?:" + ANY_DOT + LABEL + ")*" + ANY_DOT + TLD + "\\b"
                    // or a bare word "at" with a spelled dot ("ravi at mail dot com"), or "at mail.com"
                    + "|" + LOCAL + "\\s+at\\s+" + LABEL + "(?:" + ANY_DOT + LABEL + ")*"
                    + "(?:" + SPELLED_DOT + "|\\.)" + TLD + "\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private ContactRedaction() {
    }

    /** {@code text} normalised, with each phone number and email replaced by {@link #HIDDEN}; null stays null. */
    public static String redact(String text) {
        if (text == null) {
            return null;
        }
        String out = EMAIL.matcher(normalise(text)).replaceAll(HIDDEN);
        Matcher digits = DIGIT_RUN.matcher(out);
        StringBuilder redacted = new StringBuilder();
        while (digits.find()) {
            long count = digits.group().chars().filter(c -> c >= '0' && c <= '9').count();
            digits.appendReplacement(redacted, count >= 10 ? HIDDEN : Matcher.quoteReplacement(digits.group()));
        }
        digits.appendTail(redacted);
        return redacted.toString();
    }

    static String normalise(String text) {
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder out = new StringBuilder(nfkc.length());
        nfkc.codePoints().forEach(cp -> {
            if (Character.getType(cp) == Character.FORMAT) {
                return;
            }
            if (Character.isDigit(cp) && (cp < '0' || cp > '9')) {
                out.append((char) ('0' + Character.digit(cp, 10)));
            } else {
                out.appendCodePoint(cp);
            }
        });
        return out.toString();
    }
}
