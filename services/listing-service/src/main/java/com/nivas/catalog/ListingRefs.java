package com.nivas.catalog;

import java.security.SecureRandom;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Public listing references: 8 characters of Crockford base32 in lower case
 * ({@code 0-9} and {@code a-z} without {@code i l o u}), 40 random bits.
 *
 * <p>Random rather than sequential so that refs cannot be enumerated to scrape
 * the catalogue or count a seller's listings. At a million listings the chance
 * that a fresh ref is taken is about one in a million; three attempts make a
 * failure practically impossible, and the unique constraint backs it.
 */
public final class ListingRefs {

    public static final String ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz";
    public static final int LENGTH = 8;
    public static final Pattern REF = Pattern.compile("^[" + ALPHABET + "]{" + LENGTH + "}$");
    static final int ATTEMPTS = 3;

    private static final SecureRandom RANDOM = new SecureRandom();

    private ListingRefs() {
    }

    public static boolean isRef(String value) {
        return value != null && REF.matcher(value).matches();
    }

    /** A fresh random ref. */
    public static String random() {
        return random(RANDOM);
    }

    static String random(java.util.Random random) {
        char[] ref = new char[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            ref[i] = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
        }
        return new String(ref);
    }

    /**
     * A ref that {@code taken} says is free, trying at most {@value #ATTEMPTS} times.
     *
     * @throws IllegalStateException when every attempt was taken
     */
    public static String unused(Predicate<String> taken) {
        return unused(taken, RANDOM);
    }

    static String unused(Predicate<String> taken, java.util.Random random) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            String ref = random(random);
            if (!taken.test(ref)) {
                return ref;
            }
        }
        throw new IllegalStateException("No free listing ref after " + ATTEMPTS + " attempts");
    }
}
