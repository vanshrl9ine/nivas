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
 * mobile numbers however they are spaced, hyphenated, bracketed, prefixed or
 * spelled out in English words; landlines with an STD code (DEC-106 b); email addresses, also with a spelled "at" and "dot"; links and
 * bare domains; and "WhatsApp me" style invitations.
 *
 * <p>The text is normalised first, as the web's redaction does (DEC-78 a): NFKC,
 * format characters such as zero-width joiners removed, every Unicode decimal
 * digit mapped to ASCII. A run of digit groups split by up to four characters
 * that are neither letters, digits nor currency signs is read as one number,
 * and it is a phone when some neighbouring groups join to a mobile number
 * ({@code [6-9]} and nine digits, optionally after {@code 0} or {@code 91}).
 * Amounts are guarded: a number grouped the Indian ({@code 45,00,000}) or the
 * international ({@code 4,500,000}) way, with a three-digit last group, ends a
 * run unless it follows another digit group (so {@code 98765 43,210} is still
 * one number); a currency sign ends a run; and groups that are all round
 * hundreds ({@code 65000-70000}) are a range, not a phone. A six-digit PIN code
 * or a year from 1900 to 2099 does not start a mobile with the groups after it,
 * and groups that each look like an area or an amount (three to five digits)
 * join only across one-character separators and only to exactly ten digits,
 * except the usual five-and-five split of a mobile. Whitespace and brackets
 * around a separator do not count towards its width, so {@code (987) 654-3210},
 * {@code 987 - 654 - 3210} and {@code 987  654  3210} join (DEC-106 a, DEC-115 b).
 * A 3-3-4 or 4-3-3 run followed directly (only whitespace and one "." or ",")
 * by an area unit ({@code 650, 850, 1100 sqft}) is a list of sizes, not a
 * mobile (DEC-115 i).
 *
 * <p>A landline is {@code 0}, a two- to four-digit area code and a six- to
 * eight-digit number, ten or eleven digits in all, written as one group or
 * with the {@code 0} and area code as the first group and one-character
 * separators ({@code 080 4123 4567}, {@code 022-2345 6789}).
 *
 * <p>Known gap, kept on purpose (DEC-99a, DEC-106 c): a mobile split six and
 * four ({@code 987654 3210}) is not found, because a PIN code followed by an
 * area reads the same way.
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
    /**
     * A real Indian or international grouping, not a fragment of a longer number:
     * nothing digit-like right before it (allowing a short separator) and no
     * further comma group after it.
     */
    private static final Pattern AMOUNT = Pattern.compile("(?<![0-9][^\\p{L}\\p{N}\\p{Sc}]{0,4})(?<![0-9A-Za-z])"
            + "(?:[0-9]{1,3}(?:,[0-9]{2})*,[0-9]{3}|[0-9]{1,3}(?:,[0-9]{3})+)(?![0-9]|,[0-9])");
    /** Digit groups joined by short gaps that are not letters, digits or currency signs. */
    private static final Pattern DIGIT_RUN = Pattern.compile("[0-9]+(?:[^\\p{L}\\p{N}\\p{Sc}]{1,4}[0-9]+)*");
    private static final Pattern GROUP = Pattern.compile("[0-9]+");
    private static final Pattern PIN_CODE = Pattern.compile("[1-9][0-9]{5}");
    private static final Pattern YEAR = Pattern.compile("19[0-9]{2}|20[0-9]{2}");
    private static final Pattern LANDLINE = Pattern.compile("0[1-9][0-9]{8,9}");
    /** Ignored when measuring a separator: whitespace and brackets (DEC-106 a, DEC-115 b). */
    /**
     * An area unit right after a run (DEC-115 i), matched on the lower-cased text that follows it: only
     * whitespace and one "." or "," may come between.
     */
    private static final Pattern AREA_UNIT_AFTER = Pattern.compile("^\\s*[.,]?\\s*(?:sq\\.?\\s*ft|sqft|sft"
            + "|sq\\.?\\s*m|sqm|sq\\.?\\s*yds?|sq\\.?\\s*yards?|square\\s+feet"
            + "|square\\s+met(?:re|er)s?|acres?|cents|guntha|gaj)\\b");
    private static final Pattern SEPARATOR_PADDING = Pattern.compile("[\\s()\\[\\]]");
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
            List<String> separators = new ArrayList<>();
            Matcher group = GROUP.matcher(run.group());
            int end = -1;
            while (group.find()) {
                if (end >= 0) {
                    separators.add(run.group().substring(end, group.start()));
                }
                groups.add(group.group());
                end = group.end();
            }
            boolean unitAfter = AREA_UNIT_AFTER.matcher(unamounted.substring(run.end())).find();
            if (spellsMobile(groups, separators, unitAfter)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether some neighbouring groups join to a mobile or a landline number. {@code separators.get(i)} is the
     * text between {@code groups.get(i)} and {@code groups.get(i + 1)}.
     */
    static boolean spellsMobile(List<String> groups, List<String> separators, boolean unitAfter) {
        for (int from = 0; from < groups.size(); from++) {
            String first = groups.get(from);
            boolean opensJoin = !PIN_CODE.matcher(first).matches() && !YEAR.matcher(first).matches();
            StringBuilder joined = new StringBuilder();
            boolean allRound = true;
            boolean allAreaLike = true;
            boolean tightSeparators = true;
            for (int to = from; to < groups.size() && joined.length() <= 13; to++) {
                if (to > from && !opensJoin) {
                    break;
                }
                String g = groups.get(to);
                joined.append(g);
                allRound &= g.length() >= 3 && g.endsWith("00");
                allAreaLike &= g.length() >= 3 && g.length() <= 5;
                if (to > from) {
                    tightSeparators &= SEPARATOR_PADDING.matcher(separators.get(to - 1)).replaceAll("").length() <= 1;
                }
                boolean mobile = joined.length() >= 10 && joined.length() <= 12 && MOBILE.matcher(joined).matches();
                boolean landline = isLandline(first, joined, to == from, tightSeparators);
                if (!mobile && !landline) {
                    continue;
                }
                if (to == from) {
                    return true;
                }
                if (allRound) {
                    continue; // a range of round amounts
                }
                if (!landline && unitAfter && to == groups.size() - 1 && isSizeList(groups.subList(from, to + 1))) {
                    continue; // "650, 850, 1100 sqft": a list of sizes (DEC-115 i)
                }
                if (landline) {
                    return true;
                }
                boolean fiveAndFive = to == from + 1 && first.length() == 5 && g.length() == 5;
                boolean areaList = allAreaLike && !(tightSeparators && joined.length() == 10);
                if (fiveAndFive || !areaList) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Three groups laid out 3-3-4 or 4-3-3, the mobile layouts a list of sizes shares (DEC-115 i). */
    private static boolean isSizeList(List<String> join) {
        if (join.size() != 3) {
            return false;
        }
        int a = join.get(0).length();
        int b = join.get(1).length();
        int c = join.get(2).length();
        return (a == 3 && b == 3 && c == 4) || (a == 4 && b == 3 && c == 3);
    }

    /** 0, a 2-4 digit area code and a 6-8 digit number: one group, or the code first and tight separators. */
    private static boolean isLandline(String first, CharSequence joined, boolean single, boolean tightSeparators) {
        if (!LANDLINE.matcher(joined).matches()) {
            return false;
        }
        if (single) {
            return true;
        }
        int number = joined.length() - first.length();
        return tightSeparators && first.length() >= 3 && first.length() <= 5 && number >= 6 && number <= 8;
    }
}
