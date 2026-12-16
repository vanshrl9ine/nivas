package com.nivas.moderation.checks;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 64-bit SimHash of a listing description (T-24): near-identical texts differ
 * in a few bits, so a Hamming distance of at most {@link #NEAR} between two
 * hashes marks a copied description.
 *
 * <p>The text is normalised (NFKC, lower case, letters and digits only) and its
 * features are its words, each weighted by how often it occurs and hashed with
 * 64-bit FNV-1a. Words did best of the feature choices tried on listing-length
 * texts (word pairs, character 4-grams, mixed hashes): about nine in ten
 * one-word edits stay within 3 bits while different homes' descriptions were 13
 * or more apart. Texts shorter than {@link #MIN_LENGTH} characters are not
 * hashed: short descriptions are alike by nature.
 */
public final class SimHash {

    public static final int MIN_LENGTH = 200;
    public static final int NEAR = 3;

    private SimHash() {
    }

    /** @return null when the text is too short to compare */
    public static Long of(String text) {
        if (text == null || text.strip().length() < MIN_LENGTH) {
            return null;
        }
        List<String> words = words(text);
        if (words.isEmpty()) {
            return null;
        }
        Map<String, Integer> features = new HashMap<>();
        for (String word : words) {
            features.merge(word, 1, Integer::sum);
        }
        int[] weights = new int[64];
        features.forEach((feature, count) -> {
            long hash = fnv1a(feature);
            for (int bit = 0; bit < 64; bit++) {
                weights[bit] += ((hash >>> bit) & 1L) == 1L ? count : -count;
            }
        });
        long simhash = 0;
        for (int bit = 0; bit < 64; bit++) {
            if (weights[bit] > 0) {
                simhash |= 1L << bit;
            }
        }
        return simhash;
    }

    public static int distance(long a, long b) {
        return Long.bitCount(a ^ b);
    }

    static List<String> words(String text) {
        String normal = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        List<String> words = new ArrayList<>();
        for (String word : normal.split("[^\\p{L}\\p{N}]+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        return words;
    }

    static long fnv1a(String value) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            hash ^= b & 0xff;
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}
