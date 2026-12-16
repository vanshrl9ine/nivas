package com.nivas.savedsearch;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.nivas.listingref.ListingRef;
import com.nivas.searchclient.SearchDtos.SearchRequest;

/**
 * Decides, in memory, whether a listing that just went live matches a saved
 * search — so an INSTANT alert can go out without a round trip to
 * search-service per saved search per new listing.
 *
 * <p>The rules mirror search-service's {@code PropertyQueryBuilder} filter by
 * filter, because the user's mental model is "the results I saw when I saved
 * this". Two consequences worth stating:
 * <ul>
 *   <li>A filter on an attribute the listing does not state is a non-match,
 *       exactly as an Elasticsearch term or range filter on a missing field is.
 *       Telling someone who asked for "semi-furnished" about a listing that never
 *       said is a false alert, and false alerts are what get unsubscribed.</li>
 *   <li>Criteria this matcher cannot evaluate faithfully — free text (scored by
 *       Elasticsearch's analysers), geo radius and map bounds, floor rules,
 *       availability dates — are not approximated. {@link #supports} says no,
 *       and the search is left to the scheduled sweep, which asks search-service
 *       and so gets the real answer an hour later rather than a wrong one now.</li>
 * </ul>
 *
 * <p>Stateless and pure: everything it needs is the criteria and the replica row.
 */
public final class InstantAlertMatcher {

    /** "4 BHK" means "4 or more", as in search. */
    static final short BEDROOM_CAP = 4;

    private InstantAlertMatcher() {
    }

    /** Whether every filter in {@code criteria} can be evaluated here. */
    public static boolean supports(SearchRequest c) {
        return !hasText(c.q())
                && c.lat() == null && c.lon() == null && c.radiusKm() == null
                && c.topLeftLat() == null && c.topLeftLon() == null
                && c.bottomRightLat() == null && c.bottomRightLon() == null
                && c.notGroundFloor() == null && c.notTopFloor() == null
                && c.minFloor() == null && c.maxFloor() == null
                && c.availableBy() == null;
    }

    /**
     * Whether {@code listing} satisfies every filter in {@code criteria}.
     *
     * <p>Only meaningful when {@link #supports} is true; an unsupported filter is
     * ignored here, which is why the caller must ask first. Recency filters
     * ({@code newInLastDays}, {@code publishedAfter}) are not checked: a listing
     * that has just gone live satisfies them by definition.
     */
    public static boolean matches(SearchRequest c, ListingRef l) {
        if (l == null || !l.isActive()) {
            return false;
        }

        if (c.listingType() != null && !c.listingType().name().equals(l.getListingType())) {
            return false;
        }
        if (hasText(c.city()) && !c.city().trim().toLowerCase(Locale.ROOT).equals(lower(l.getCity()))) {
            return false;
        }
        if (notEmpty(c.localitySlugs()) && !c.localitySlugs().contains(l.getLocalitySlug())) {
            return false;
        }
        if (notEmpty(c.propertyTypes()) && !names(c.propertyTypes()).contains(l.getPropertyType())) {
            return false;
        }
        if (notEmpty(c.furnishing()) && !names(c.furnishing()).contains(l.getFurnishing())) {
            return false;
        }
        if (notEmpty(c.possessionStatuses()) && !names(c.possessionStatuses()).contains(l.getPossessionStatus())) {
            return false;
        }
        if (notEmpty(c.facings()) && !names(c.facings()).contains(l.getFacing())) {
            return false;
        }

        // Asymmetric on purpose (see TenantPreference#matchable): a bachelor sees
        // listings for bachelors and for anyone. A rental that states no
        // preference is open to anyone, as search treats it.
        if (c.tenantPreference() != null) {
            boolean unstatedRental = l.getTenantPreference() == null && "RENT".equals(l.getListingType());
            if (!unstatedRental && !names(c.tenantPreference().matchable()).contains(l.getTenantPreference())) {
                return false;
            }
        }

        if (!inRange(l.getPrice(), c.minPrice(), c.maxPrice())) {
            return false;
        }
        if (notEmpty(c.bedrooms()) && !bedroomsMatch(c.bedrooms(), l.getBedrooms())) {
            return false;
        }
        if ((c.minAreaSqft() != null || c.maxAreaSqft() != null)
                && !inRange(l.getAreaSqft(), c.minAreaSqft(), c.maxAreaSqft())) {
            return false;
        }

        // "At least", not "exactly" — nobody wants a home rejected for having one
        // more bathroom than they asked for.
        if (c.minBathrooms() != null && !atLeast(l.getBathrooms(), c.minBathrooms())) {
            return false;
        }
        if (c.minBalconies() != null && !atLeast(l.getBalconies(), c.minBalconies())) {
            return false;
        }
        if (c.maxAgeYears() != null && !atMost(l.getAgeYears(), c.maxAgeYears())) {
            return false;
        }
        if (c.maxPricePerSqft() != null && !inRange(l.getPricePerSqft(), null, c.maxPricePerSqft())) {
            return false;
        }
        if (c.maxMaintenanceMonthly() != null
                && !inRange(l.getMaintenanceMonthly(), null, c.maxMaintenanceMonthly())) {
            return false;
        }
        if (c.minImageCount() != null && l.getImageCount() < c.minImageCount()) {
            return false;
        }

        if (Boolean.TRUE.equals(c.priceNegotiableOnly()) && !l.isPriceNegotiable()) {
            return false;
        }
        if (Boolean.TRUE.equals(c.verifiedOnly()) && !l.isVerified()) {
            return false;
        }
        if (Boolean.TRUE.equals(c.reraApprovedOnly()) && !hasText(l.getReraId())) {
            return false;
        }
        // Strictly positive: zero is how the producer writes "no drop".
        if (Boolean.TRUE.equals(c.priceReducedOnly())
                && (l.getPriceDropPercent() == null || l.getPriceDropPercent().signum() <= 0)) {
            return false;
        }
        // ALL of them, not any — a filter, not a preference.
        if (notEmpty(c.amenities()) && !l.amenityNames().containsAll(names(c.amenities()))) {
            return false;
        }

        return true;
    }

    private static boolean bedroomsMatch(List<Short> wanted, Short actual) {
        if (actual == null) {
            return false;
        }
        for (Short b : wanted) {
            if (b == null) {
                continue;
            }
            if (b >= BEDROOM_CAP ? actual >= BEDROOM_CAP : actual.equals(b)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inRange(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (min == null && max == null) {
            return true;
        }
        if (value == null) {
            return false;
        }
        return (min == null || value.compareTo(min) >= 0) && (max == null || value.compareTo(max) <= 0);
    }

    private static boolean inRange(Integer value, Integer min, Integer max) {
        if (value == null) {
            return false;
        }
        return (min == null || value >= min) && (max == null || value <= max);
    }

    private static boolean atLeast(Short value, Short min) {
        return value != null && value >= min;
    }

    private static boolean atMost(Short value, Short max) {
        return value != null && value <= max;
    }

    private static List<String> names(Collection<? extends Enum<?>> values) {
        return values.stream().filter(Objects::nonNull).map(Enum::name).toList();
    }

    private static boolean notEmpty(Collection<?> values) {
        return values != null && !values.isEmpty();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String lower(String value) {
        return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
