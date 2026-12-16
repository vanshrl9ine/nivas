package com.nivas.common.text;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds contact details in free text a seller wrote (F-26, BE1-18): Indian
 * mobile numbers however they are spaced, hyphenated, prefixed or spelled out in
 * English words; email addresses, also with a spelled "at" and "dot"; links and
 * bare domains; and "WhatsApp me" style invitations.
 *
 * <p>The text is normalised first, as the web's redaction does (DEC-78 a): NFKC,
 * format characters such as zero-width joiners removed, every Unicode decimal
 * digit mapped to ASCII. A run of digit groups split by up to four characters
 * that are neither letters, digits nor currency signs is read as one number,
 * and it is a phone when some neighbouring groups join to a mobile number
 * ({@code [6-9]} and nine digits, optionally after {@code 0} or {@code 91}).
 * Amounts are guarded: a comma-grouped number ({@code 45,00,000}) or a currency
 * sign ends a run, and groups that are all round hundreds ({@code 65000-70000})
 * are a range, not a phone. Areas, PIN codes and years do not start a mobile.
 */
public final class ContactDetails {

    /** What was found. The name is the {@code publish_check_blocked} check detail. */
    public enum Kind {
        PHONE, EMAIL, LINK, MESSAGING
    }

    private static final Map<String, String> NUMBER_WORDS = Map.of("zero", "0", "one", "1", "two", "2", "three",
            "3", "four", "4", "five", "5", "six", "6", "seven", "7", "eight", "8", "nine", "9");
    private static final Pattern WORD_DIGIT = Pattern.compile(
            "\\b(?:(double|triple)\\s+)?(zero|one|two|three|four|five|six|seven|eight|nine)\\b");
    private static final Pattern AMOUNT = Pattern.compile("\\b[0-9]{1,3}(?:,[0-9]{2,3})+\\b");
    /** Digit groups joined by short gaps that are not letters, digits or currency signs. */
    private static final Pattern DIGIT_RUN = Pattern.compile("[0-9]+(?:[^\\p{L}\\p{N}\\p{Sc}]{1,4}[0-9]+)*");
    private static final Pattern GROUP = Pattern.compile("[0-9]+");
    private static final Pattern MOBILE = Pattern.compile("(?:0|91)?[6-9][0-9]{9}");

    private static final Pattern EMAIL = Pattern.compile("[a-z0-9._%+-]+@[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.[a-z]{2,}");
    private static final Pattern SPELLED_EMAIL = Pattern.compile(
            "[a-z0-9._%+-]+\\s*(?:[(\\[{<]\\s*at\\s*[)\\]}>]|\\s+at\\s+)\\s*[a-z0-9-]+\\s*"
                    + "(?:[(\\[{<]\\s*dot\\s*[)\\]}>]|\\s+dot\\s+|\\.)\\s*(?:com|in|net|org|co)\\b");
    private static final Pattern LINK = Pattern.compile("\\bhttps?://|\\bwww\\.");
    /**
     * A bare domain. Matched on the text before lower-casing, with a lower-case
     * top-level domain, so a missing space after a sentence ("Indiranagar.In the
     * evening") is not a link.
     */
    private static final Pattern BARE_DOMAIN = Pattern.compile(
            "\\b[A-Za-z0-9-]{2,}\\.(?:com|net|org|io|me|app|ly|link|info|biz|co\\.in|in)"
                    + "(?=$|[\\s/,;:!?)\\]]|\\.(?:\\s|$))");
    private static final Pattern MESSAGING = Pattern.compile(
            "\\bwhats\\s*app\\s*(?:me|us|on|at|no\\b|num|number|[:+0-9])"
                    + "|\\b(?:on|via|over|at)\\s+whats\\s*app\\b"
                    + "|\\b(?:telegram|signal)\\s+(?:me|us)\\b");

    private ContactDetails() {
    }

    /** The first kind of contact detail in {@code text}, if any. */
    public static Optional<Kind> find(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String cased = normalise(text);
        String normal = cased.toLowerCase(Locale.ROOT);
        if (EMAIL.matcher(normal).find() || SPELLED_EMAIL.matcher(normal).find()) {
            return Optional.of(Kind.EMAIL);
        }
        if (LINK.matcher(normal).find() || BARE_DOMAIN.matcher(cased).find()) {
            return Optional.of(Kind.LINK);
        }
        if (MESSAGING.matcher(normal).find()) {
            return Optional.of(Kind.MESSAGING);
        }
        if (hasMobile(spellDigits(normal))) {
            return Optional.of(Kind.PHONE);
        }
        return Optional.empty();
    }

    public static boolean contains(String text) {
        return find(text).isPresent();
    }

    /** NFKC, no format characters, ASCII digits; case kept. */
    static String normalise(String text) {
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "");
        StringBuilder out = new StringBuilder(nfkc.length());
        nfkc.codePoints().forEach(cp -> {
            if (Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER) {
                out.append((char) ('0' + Character.digit(cp, 10)));
            } else {
                out.appendCodePoint(cp);
            }
        });
        return out.toString();
    }

    /** "nine eight double seven" becomes "9 8 77". */
    static String spellDigits(String text) {
        Matcher m = WORD_DIGIT.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String digit = NUMBER_WORDS.get(m.group(2));
            int times = m.group(1) == null ? 1 : m.group(1).equals("double") ? 2 : 3;
            m.appendReplacement(out, digit.repeat(times));
        }
        m.appendTail(out);
        return out.toString();
    }

    static boolean hasMobile(String text) {
        // An amount written with thousands separators is a price, and ends any run.
        String unamounted = AMOUNT.matcher(text).replaceAll(" ¤ ");
        Matcher run = DIGIT_RUN.matcher(unamounted);
        while (run.find()) {
            List<String> groups = new ArrayList<>();
            Matcher group = GROUP.matcher(run.group());
            while (group.find()) {
                groups.add(group.group());
            }
            if (spellsMobile(groups)) {
                return true;
            }
        }
        return false;
    }

    /** Whether some neighbouring groups join to a mobile number, unless they are a range of round amounts. */
    static boolean spellsMobile(List<String> groups) {
        for (int from = 0; from < groups.size(); from++) {
            StringBuilder joined = new StringBuilder();
            boolean allRound = true;
            for (int to = from; to < groups.size() && joined.length() <= 13; to++) {
                String g = groups.get(to);
                joined.append(g);
                allRound &= g.length() >= 3 && g.endsWith("00");
                if (joined.length() >= 10 && joined.length() <= 12 && MOBILE.matcher(joined).matches()
                        && !(allRound && to > from)) {
                    return true;
                }
            }
        }
        return false;
    }
}
