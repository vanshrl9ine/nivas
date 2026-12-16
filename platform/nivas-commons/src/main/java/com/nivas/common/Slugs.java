package com.nivas.common;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;

/**
 * URL slugs, built the same way in every service.
 *
 * <p>{@link #slugify} rules (tech-design §2.2): NFKD-normalise and strip
 * combining marks ({@code é → e}); {@code &} becomes {@code and}; apostrophes are
 * dropped ({@code Children's → childrens}); letters and digits outside ASCII that
 * survive NFKD are dropped; every other run of characters outside
 * {@code [a-z0-9]} becomes one hyphen; leading and trailing hyphens are trimmed;
 * the result is cut to at most {@value #MAX_LENGTH} characters at the last
 * hyphen. If nothing is left, the (slugified) fallback is used. No ICU: places
 * are curated reference data with an explicit ASCII slug, so this only has to be
 * safe, not a perfect transliteration.
 *
 * <p>{@link #listingSlug} is the listing URL slug (backlog §3.2), computed from
 * structured fields only, never from the seller's free-text title.
 */
public final class Slugs {

    /** Longest slug produced. */
    public static final int MAX_LENGTH = 80;

    /** What every slug matches: lower-case ASCII words joined by single hyphens. */
    public static final Pattern SLUG = Pattern.compile("^[a-z0-9]+(-[a-z0-9]+)*$");

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern APOSTROPHES = Pattern.compile("['‘’ʼ`´]");
    private static final Pattern NON_ASCII_LETTERS_AND_DIGITS = Pattern.compile("[\\p{L}\\p{N}&&[^\\p{ASCII}]]+");
    private static final Pattern SEPARATORS = Pattern.compile("[^a-z0-9]+");

    private Slugs() {
    }

    /** Whether {@code value} is already a valid slug. */
    public static boolean isSlug(String value) {
        return value != null && value.length() <= MAX_LENGTH && SLUG.matcher(value).matches();
    }

    /** {@link #slugify(String, String)} with no fallback: may return an empty string. */
    public static String slugify(String input) {
        return slugify(input, null);
    }

    /**
     * Turns free text into a slug.
     *
     * @param fallback used (slugified) when {@code input} leaves nothing; may be
     *                 null, in which case the result can be empty
     */
    public static String slugify(String input, String fallback) {
        String slug = clean(input);
        if (slug.isEmpty() && fallback != null) {
            slug = clean(fallback);
        }
        return slug;
    }

    /**
     * The listing URL slug:
     * {@code {bhk}-bhk-{type}-for-{rent|sale}-in-{localityUrlSlug}-{citySlug}}.
     *
     * <ul>
     *   <li>Type words: APARTMENT {@code apartment}, INDEPENDENT_HOUSE
     *       {@code independent-house}, VILLA {@code villa}, PENTHOUSE
     *       {@code penthouse}, STUDIO {@code studio-apartment}, PLOT
     *       {@code residential-plot}, OFFICE {@code office-space}, SHOP
     *       {@code shop}; unknown {@code property}.</li>
     *   <li>No bhk prefix for studios, plots, offices and shops, or when
     *       {@code bedrooms} is null or 0.</li>
     *   <li>No locality: {@code …-in-{citySlug}}; no place at all: no {@code -in-}
     *       part; no listing type: no {@code -for-} part.</li>
     *   <li>At most {@value #MAX_LENGTH} characters, cut at a hyphen.</li>
     * </ul>
     *
     * Example: {@code 3-bhk-independent-house-for-sale-in-koramangala-bengaluru}.
     */
    public static String listingSlug(Integer bedrooms, PropertyType propertyType, ListingType listingType,
            String localityUrlSlug, String citySlug) {
        StringBuilder text = new StringBuilder();
        if (bedrooms != null && bedrooms > 0 && hasBedrooms(propertyType)) {
            text.append(bedrooms).append(" bhk ");
        }
        text.append(typeWords(propertyType));
        if (listingType != null) {
            text.append(" for ").append(listingType == ListingType.RENT ? "rent" : "sale");
        }
        String locality = clean(localityUrlSlug);
        String city = clean(citySlug);
        if (!locality.isEmpty() || !city.isEmpty()) {
            text.append(" in ").append(locality).append(' ').append(city);
        }
        return slugify(text.toString(), typeWords(propertyType));
    }

    /** {@link #listingSlug(Integer, PropertyType, ListingType, String, String)} for a {@code short} bedroom count. */
    public static String listingSlug(Short bedrooms, PropertyType propertyType, ListingType listingType,
            String localityUrlSlug, String citySlug) {
        return listingSlug(bedrooms == null ? null : bedrooms.intValue(), propertyType, listingType,
                localityUrlSlug, citySlug);
    }

    /** The type phrase of a property type, e.g. {@code independent-house}. */
    public static String typeWords(PropertyType propertyType) {
        if (propertyType == null) {
            return "property";
        }
        return switch (propertyType) {
            case APARTMENT -> "apartment";
            case INDEPENDENT_HOUSE -> "independent-house";
            case VILLA -> "villa";
            case PENTHOUSE -> "penthouse";
            case STUDIO -> "studio-apartment";
            case PLOT -> "residential-plot";
            case OFFICE -> "office-space";
            case SHOP -> "shop";
        };
    }

    private static boolean hasBedrooms(PropertyType propertyType) {
        return propertyType == null || !(propertyType == PropertyType.STUDIO || propertyType.isLand()
                || propertyType.isCommercial());
    }

    private static String clean(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String s = Normalizer.normalize(input, Normalizer.Form.NFKD);
        s = COMBINING_MARKS.matcher(s).replaceAll("");
        s = s.replace("&", " and ");
        s = APOSTROPHES.matcher(s).replaceAll("");
        s = s.toLowerCase(Locale.ROOT);
        s = NON_ASCII_LETTERS_AND_DIGITS.matcher(s).replaceAll("");
        s = SEPARATORS.matcher(s).replaceAll("-");
        s = trimHyphens(s);
        return cut(s);
    }

    private static String cut(String slug) {
        if (slug.length() <= MAX_LENGTH) {
            return slug;
        }
        if (slug.charAt(MAX_LENGTH) == '-') {
            return slug.substring(0, MAX_LENGTH);
        }
        int lastHyphen = slug.lastIndexOf('-', MAX_LENGTH - 1);
        // A single word longer than the limit has no hyphen to cut at: cut hard.
        return lastHyphen > 0 ? slug.substring(0, lastHyphen) : slug.substring(0, MAX_LENGTH);
    }

    private static String trimHyphens(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '-') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == '-') {
            end--;
        }
        return s.substring(start, end);
    }
}
