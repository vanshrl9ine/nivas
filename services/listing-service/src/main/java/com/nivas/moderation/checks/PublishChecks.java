package com.nivas.moderation.checks;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ValidationException;
import com.nivas.common.text.ContactDetails;
import com.nivas.moderation.ListingFlags;

/**
 * The automated publish checks (F-26, BE1-18, T-24), run when a listing goes
 * live and when a live listing is edited:
 * <ol>
 *   <li>contact details in the title or description: refused,
 *       {@code contact_details_in_text};</li>
 *   <li>the same seller's live listing in the same locality with the same BHK
 *       and type of deal at a price within 5 %: refused,
 *       {@code duplicate_own_listing};</li>
 *   <li>another seller's live listing in the same city with a near-identical
 *       description (SimHash, Hamming at most 3, descriptions of 200
 *       characters or more) or photo (dHash, Hamming at most 6; for a pasted
 *       link, the same link): published and
 *       flagged {@code DUPLICATE_TEXT} / {@code DUPLICATE_PHOTO};</li>
 *   <li>a price under 30 % or over 300 % of the locality median for that BHK
 *       and type, with at least 5 comparables: a warning the seller confirms,
 *       then flagged {@code PRICE_OUTLIER}. Run on create and on an edit that
 *       changes the price or what it is compared with, because the request is
 *       where {@code confirmWarnings} travels.</li>
 * </ol>
 * Flags land in the AUTO_FLAGGED moderation queue, once per open code.
 */
@Component
public class PublishChecks {

    public static final String CONTACT_DETAILS = "contact_details_in_text";
    public static final String DUPLICATE_OWN = "duplicate_own_listing";
    public static final String PRICE_OUTLIER = "PRICE_OUTLIER";
    static final String CONTACT_MESSAGE = "Contact details can't go in the description. "
            + "Seekers reach you through Nivas.";
    static final String DUPLICATE_MESSAGE = "You already have this home live.";
    static final BigDecimal SAME_PRICE = new BigDecimal("0.05");
    static final BigDecimal LOW = new BigDecimal("0.30");
    static final BigDecimal HIGH = new BigDecimal("3.00");
    static final int MIN_COMPARABLES = 5;
    static final int NEAR_PHOTO = 6;

    private static final Logger log = LoggerFactory.getLogger(PublishChecks.class);

    private final JdbcTemplate jdbc;
    private final ListingFlags flags;
    private final PriceStats priceStats;

    public PublishChecks(JdbcTemplate jdbc, ListingFlags flags, PriceStats priceStats) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.priceStats = priceStats;
    }

    /** Checks 1 and 2. @throws ValidationException 400 when either fails */
    public void requireAllowed(Property property) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        ContactDetails.find(property.getTitle()).ifPresent(kind -> errors.add(
                new ApiException.FieldError("title", CONTACT_DETAILS, CONTACT_MESSAGE)));
        ContactDetails.find(property.getDescription()).ifPresent(kind -> errors.add(
                new ApiException.FieldError("description", CONTACT_DETAILS, CONTACT_MESSAGE)));
        // Review B1-W3-6: photo captions are public text too.
        for (int i = 0; i < property.getImages().size(); i++) {
            if (ContactDetails.contains(property.getImages().get(i).getCaption())) {
                errors.add(new ApiException.FieldError("images[" + i + "].caption", CONTACT_DETAILS, CONTACT_MESSAGE));
            }
        }
        // RC-WEB-CORRECTNESS-1 (DEC-115 c): a PUBLIC address line is shown as typed. A PRIVATE one never leaves
        // the service except to a seeker the seller has accepted, so it is not checked.
        if (property.getAddressVisibility() == com.nivas.contracts.listing.AddressVisibility.PUBLIC
                && ContactDetails.contains(property.getAddressLine())) {
            errors.add(new ApiException.FieldError("addressLine", CONTACT_DETAILS, CONTACT_MESSAGE));
        }
        if (!errors.isEmpty()) {
            log.info("Publish check blocked listing {}: {}", property.getId(), CONTACT_DETAILS);
            throw new ValidationException(CONTACT_MESSAGE, errors);
        }
        if (hasOwnTwin(property)) {
            log.info("Publish check blocked listing {}: {}", property.getId(), DUPLICATE_OWN);
            throw new ValidationException(DUPLICATE_MESSAGE,
                    List.of(new ApiException.FieldError("listing", DUPLICATE_OWN, DUPLICATE_MESSAGE)));
        }
    }

    private boolean hasOwnTwin(Property property) {
        if (property.getLocality() == null || property.getPrice() == null) {
            return false;
        }
        BigDecimal price = property.getPrice();
        Long twins = jdbc.queryForObject("""
                SELECT count(*) FROM properties
                WHERE owner_id = ? AND id <> ? AND status = 'ACTIVE' AND locality_id = ?
                  AND listing_type = ? AND property_type = ? AND bedrooms IS NOT DISTINCT FROM ?
                  AND (bedrooms IS NOT NULL
                       OR coalesce(carpet_area_sqft, built_up_area_sqft) = CAST(? AS integer))
                  AND price BETWEEN ? AND ?
                """, Long.class, property.getOwnerId(), property.getId(), property.getLocality().getId(),
                property.getListingType().name(), property.getPropertyType().name(), property.getBedrooms(),
                property.effectiveAreaSqft(),
                price.multiply(BigDecimal.ONE.subtract(SAME_PRICE)), price.multiply(BigDecimal.ONE.add(SAME_PRICE)));
        return twins != null && twins > 0;
    }

    /** Check 3: flags only; the listing stays live. */
    public void flagCopies(Property property, Instant at) {
        if (property.getId() == null) {
            return;
        }
        Long simhash = property.getDescriptionSimhash();
        if (simhash != null) {
            hashMissingDescriptions(property.getCity());
            List<String> refs = jdbc.queryForList("""
                    SELECT coalesce(public_ref, id::text) FROM properties
                    WHERE city = ? AND owner_id <> ? AND status = 'ACTIVE' AND description_simhash IS NOT NULL
                      AND bit_count(int8send(description_simhash # ?)) <= ?
                    ORDER BY published_at LIMIT 3
                    """, String.class, property.getCity(), property.getOwnerId(), simhash, SimHash.NEAR);
            if (!refs.isEmpty()) {
                flags.raiseOnce(property.getId(), "DUPLICATE_TEXT", detail("Description close to", refs), at);
            }
        }
        List<String> photoRefs = jdbc.queryForList("""
                SELECT DISTINCT coalesce(p.public_ref, p.id::text) FROM media_uploads mine
                JOIN media_uploads theirs ON theirs.dhash IS NOT NULL AND theirs.id <> mine.id
                     AND bit_count(int8send(mine.dhash # theirs.dhash)) <= ?
                JOIN properties p ON p.id = theirs.attached_property_id
                WHERE mine.attached_property_id = ? AND mine.dhash IS NOT NULL
                  AND p.owner_id <> ? AND p.status = 'ACTIVE'
                LIMIT 3
                """, String.class, NEAR_PHOTO, property.getId(), property.getOwnerId());
        if (photoRefs.isEmpty()) {
            photoRefs = pastedFromOthers(property);
        }
        if (!photoRefs.isEmpty()) {
            flags.raiseOnce(property.getId(), "DUPLICATE_PHOTO", detail("Photo close to", photoRefs), at);
        }
    }

    /**
     * W3-QA1-BE1-2: a pasted link is never downloaded, so it has no hash. The
     * same link on another seller's live listing, pasted or uploaded there, is
     * the same photo.
     */
    private List<String> pastedFromOthers(Property property) {
        String[] pasted = property.getImages().stream().filter(image -> image.getMediaId() == null)
                .map(PropertyImage::getUrl).distinct().toArray(String[]::new);
        if (pasted.length == 0) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT DISTINCT coalesce(p.public_ref, p.id::text) FROM property_images i
                JOIN properties p ON p.id = i.property_id
                WHERE i.url = ANY (?) AND p.owner_id <> ? AND p.status = 'ACTIVE'
                LIMIT 3
                """, String.class, pasted, property.getOwnerId());
    }

    /** Listings saved before the hash existed get it on first comparison. */
    private void hashMissingDescriptions(String city) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, description FROM properties
                WHERE city = ? AND status = 'ACTIVE' AND description_simhash IS NULL
                  AND length(regexp_replace(description, '^\\s+|\\s+$', '', 'g')) >= ?
                  AND description ~ '[[:alnum:]]'
                ORDER BY id
                LIMIT 500
                """, city, SimHash.MIN_LENGTH);
        for (Map<String, Object> row : rows) {
            Long hash = SimHash.of((String) row.get("description"));
            if (hash != null) {
                jdbc.update("UPDATE properties SET description_simhash = ? WHERE id = ? "
                        + "AND description_simhash IS NULL", hash, row.get("id"));
            }
        }
    }

    private static String detail(String prefix, Collection<String> refs) {
        return prefix + " " + String.join(", ", refs);
    }

    /**
     * Check 4.
     *
     * @param confirmed     the warning codes the seller confirmed
     * @param localitySlug  the global locality key, such as {@code bengaluru-koramangala}
     * @throws PublishWarning 422 when the price is an outlier and not confirmed
     */
    public void checkPrice(Property property, String citySlug, String localitySlug, Collection<String> confirmed,
            Instant at) {
        if (property.getPrice() == null || localitySlug == null || citySlug == null
                || property.getBedrooms() == null) {
            return;
        }
        var stats = priceStats.lookup(new PriceStats.Query(citySlug, localitySlug, property.getListingType().name(),
                property.getPropertyType().name(), property.getBedrooms())).orElse(null);
        if (stats == null || stats.median() == null || stats.count() < MIN_COMPARABLES
                || stats.median().signum() <= 0) {
            return;
        }
        BigDecimal ratio = property.getPrice().divide(stats.median(), 4, RoundingMode.HALF_UP);
        if (ratio.compareTo(LOW) >= 0 && ratio.compareTo(HIGH) <= 0) {
            return;
        }
        BigDecimal median = stats.median().setScale(0, RoundingMode.HALF_UP);
        if (confirmed == null || !confirmed.contains(PRICE_OUTLIER)) {
            log.info("Publish check warned listing {}: {}", property.getId(), PRICE_OUTLIER);
            throw new PublishWarning(PRICE_OUTLIER, median);
        }
        flags.raiseOnce(property.getId(), PRICE_OUTLIER, "Price " + property.getPrice().setScale(0,
                RoundingMode.HALF_UP).toPlainString() + "; locality median " + median.toPlainString() + " ("
                + stats.count() + " homes)", at);
    }

    /** 422 {@code publish_warning} with {@code warnings: [{code, median}]}. */
    public static final class PublishWarning extends ApiException {

        private final List<Map<String, Object>> warnings;

        public PublishWarning(String code, BigDecimal median) {
            super(org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT, "publish_warning",
                    "This price is far from similar homes nearby. Check it, or confirm to publish anyway.");
            this.warnings = List.of(Map.of("code", code, "median", median));
        }

        @Override
        public Map<String, Object> getExtraProperties() {
            return Map.of("warnings", warnings);
        }
    }
}
