package com.nivas.savedsearch;

import static com.nivas.listingref.TestListings.criteria;
import static com.nivas.listingref.TestListings.listing;
import static com.nivas.listingref.TestListings.ref;
import static com.nivas.listingref.TestListings.with;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;


/**
 * The in-memory matcher behind instant alerts.
 *
 * <p>The bar is "agrees with search-service": a saved search should alert on
 * exactly the listings the user would have seen by re-running it. A false
 * positive is spam; a false negative is a missed flat.
 */
class InstantAlertMatcherTest {

    private static final Map<String, Object> LISTING = listing(UUID.randomUUID());

    private static boolean matches(Map<String, Object> criteria) {
        return matches(criteria, LISTING);
    }

    private static boolean matches(Map<String, Object> criteria, Map<String, Object> listing) {
        return InstantAlertMatcher.matches(criteria(criteria), ref(listing));
    }

    @Test
    @DisplayName("empty criteria match any live listing")
    void emptyCriteriaMatch() {
        assertThat(matches(Map.of())).isTrue();
    }

    @Test
    @DisplayName("a listing that is not ACTIVE never matches")
    void inactiveNeverMatches() {
        assertThat(matches(Map.of(), with(LISTING, "status", "RENTED"))).isFalse();
        assertThat(InstantAlertMatcher.matches(criteria(Map.of()), null)).isFalse();
    }

    @Nested
    class Location {

        @Test
        @DisplayName("city matches case- and whitespace-insensitively, as search's lower-cased term does")
        void cityIgnoresCase() {
            assertThat(matches(Map.of("city", "  bengaluru "))).isTrue();
            assertThat(matches(Map.of("city", "BENGALURU"))).isTrue();
            assertThat(matches(Map.of("city", "Pune"))).isFalse();
        }

        @Test
        @DisplayName("a blank city is no filter")
        void blankCityIsNoFilter() {
            assertThat(matches(Map.of("city", "  "))).isTrue();
        }

        @Test
        @DisplayName("a listing with no city does not match a city filter")
        void missingCityDoesNotMatch() {
            assertThat(matches(Map.of("city", "Bengaluru"), with(LISTING, "city", null))).isFalse();
        }

        @Test
        @DisplayName("locality matches any of the given slugs")
        void localityAnyOf() {
            assertThat(matches(Map.of("localitySlugs", List.of("indiranagar-bengaluru", "koramangala-bengaluru"))))
                    .isTrue();
            assertThat(matches(Map.of("localitySlugs", List.of("indiranagar-bengaluru")))).isFalse();
            assertThat(matches(Map.of("localitySlugs", List.of()))).isTrue();
        }
    }

    @Nested
    class Kind {

        @Test
        @DisplayName("API-10: a rental with no stated tenant preference is open to anyone; a sale never matches")
        void tenantPreference() {
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"))).as("unstated rental").isTrue();
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"), with(LISTING, "tenantPreference", "ANY")))
                    .isTrue();
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"), with(LISTING, "tenantPreference", "FAMILY")))
                    .isFalse();
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"), with(LISTING, "listingType", "SALE")))
                    .isFalse();
        }

        @Test
        @DisplayName("listing type must be equal")
        void listingType() {
            assertThat(matches(Map.of("listingType", "RENT"))).isTrue();
            assertThat(matches(Map.of("listingType", "SALE"))).isFalse();
        }

        @Test
        @DisplayName("property type matches any of the given")
        void propertyType() {
            assertThat(matches(Map.of("propertyTypes", List.of("VILLA", "APARTMENT")))).isTrue();
            assertThat(matches(Map.of("propertyTypes", List.of("VILLA")))).isFalse();
        }

        @Test
        @DisplayName("furnishing matches any of the given; a listing that does not say never matches")
        void furnishing() {
            assertThat(matches(Map.of("furnishing", List.of("SEMI_FURNISHED", "FULLY_FURNISHED")))).isTrue();
            assertThat(matches(Map.of("furnishing", List.of("UNFURNISHED")))).isFalse();
            assertThat(matches(Map.of("furnishing", List.of("SEMI_FURNISHED")), with(LISTING, "furnishing", null)))
                    .as("telling someone who asked for semi-furnished about a listing that never said is a false alert")
                    .isFalse();
        }
    }

    @Nested
    class Bedrooms {

        @ParameterizedTest(name = "{0} BHK wanted [{1}] -> {2}")
        @CsvSource({
                "2, '2', true",
                "2, '1;3', false",
                "2, '1;2;3', true",
                "4, '4', true",
                "5, '4', true",       // 4 means "4 or more"
                "7, '4', true",
                "3, '4', false",
                "5, '5', true",       // anything at or above the cap behaves as 4+
                "4, '6', true",
                "1, '1;4', true",
        })
        void bedroomRules(int actual, String wanted, boolean expected) {
            List<Integer> asked = java.util.Arrays.stream(wanted.split(";")).map(Integer::valueOf).toList();
            assertThat(matches(Map.of("bedrooms", asked), with(LISTING, "bedrooms", actual))).isEqualTo(expected);
        }

        @Test
        @DisplayName("a listing with no bedroom count does not match a bedroom filter")
        void missingBedrooms() {
            assertThat(matches(Map.of("bedrooms", List.of(2)), with(LISTING, "bedrooms", null))).isFalse();
        }
    }

    @Nested
    class Price {

        @ParameterizedTest(name = "min={0} max={1} -> {2}")
        @CsvSource({
                ",,true",
                "25000,,true",
                "30000,,true",        // bounds are inclusive, like search's range
                "30001,,false",
                ",30000,true",
                ",29999,false",
                "20000,40000,true",
                "31000,40000,false",
        })
        void priceRange(Integer min, Integer max, boolean expected) {
            Map<String, Object> c = new java.util.HashMap<>();
            if (min != null) {
                c.put("minPrice", min);
            }
            if (max != null) {
                c.put("maxPrice", max);
            }
            assertThat(matches(c)).isEqualTo(expected);
        }

        @Test
        @DisplayName("decimal prices compare by value, not scale")
        void decimalScale() {
            assertThat(matches(Map.of("maxPrice", "30000.00"), with(LISTING, "price", "30000"))).isTrue();
        }

        @Test
        @DisplayName("price per sq.ft and maintenance are upper bounds; missing values do not match")
        void perSqftAndMaintenance() {
            Map<String, Object> l = with(LISTING, "pricePerSqft", 27, "maintenanceMonthly", 2000);
            assertThat(matches(Map.of("maxPricePerSqft", 30), l)).isTrue();
            assertThat(matches(Map.of("maxPricePerSqft", 20), l)).isFalse();
            assertThat(matches(Map.of("maxMaintenanceMonthly", 2500), l)).isTrue();
            assertThat(matches(Map.of("maxMaintenanceMonthly", 1500), l)).isFalse();
            assertThat(matches(Map.of("maxMaintenanceMonthly", 1500))).isFalse();
        }

        @Test
        @DisplayName("price-reduced-only needs a strictly positive drop")
        void priceReduced() {
            assertThat(matches(Map.of("priceReducedOnly", true), with(LISTING, "priceDropPercent", 5))).isTrue();
            assertThat(matches(Map.of("priceReducedOnly", true), with(LISTING, "priceDropPercent", 0))).isFalse();
            assertThat(matches(Map.of("priceReducedOnly", false), with(LISTING, "priceDropPercent", 0))).isTrue();
        }
    }

    @Nested
    class Size {

        @Test
        @DisplayName("area range is inclusive and uses carpet area")
        void area() {
            assertThat(matches(Map.of("minAreaSqft", 1100, "maxAreaSqft", 1100))).isTrue();
            assertThat(matches(Map.of("minAreaSqft", 1200))).isFalse();
            assertThat(matches(Map.of("maxAreaSqft", 1000))).isFalse();
        }

        @Test
        @DisplayName("bathrooms and balconies are at-least, age is at-most")
        void atLeastAtMost() {
            Map<String, Object> l = with(LISTING, "balconies", 1, "ageYears", 5);
            assertThat(matches(Map.of("minBathrooms", 1), l)).isTrue();
            assertThat(matches(Map.of("minBathrooms", 3), l)).isFalse();
            assertThat(matches(Map.of("minBalconies", 1), l)).isTrue();
            assertThat(matches(Map.of("minBalconies", 2), l)).isFalse();
            assertThat(matches(Map.of("maxAgeYears", 5), l)).isTrue();
            assertThat(matches(Map.of("maxAgeYears", 4), l)).isFalse();
        }

        @Test
        @DisplayName("minimum photo count")
        void images() {
            assertThat(matches(Map.of("minImageCount", 6))).isTrue();
            assertThat(matches(Map.of("minImageCount", 7))).isFalse();
        }
    }

    @Nested
    class Flags {

        @Test
        @DisplayName("verified, RERA and negotiable toggles only filter when true")
        void toggles() {
            assertThat(matches(Map.of("verifiedOnly", true))).isFalse();
            assertThat(matches(Map.of("verifiedOnly", true), with(LISTING, "verified", true))).isTrue();
            assertThat(matches(Map.of("verifiedOnly", false))).isTrue();

            assertThat(matches(Map.of("reraApprovedOnly", true))).isFalse();
            assertThat(matches(Map.of("reraApprovedOnly", true), with(LISTING, "reraId", "PRM/KA/RERA/1"))).isTrue();

            assertThat(matches(Map.of("priceNegotiableOnly", true))).isFalse();
            assertThat(matches(Map.of("priceNegotiableOnly", true), with(LISTING, "priceNegotiable", true))).isTrue();
        }

        @Test
        @DisplayName("tenant preference is asymmetric: a bachelor sees BACHELORS and ANY listings")
        void tenantPreference() {
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"), with(LISTING, "tenantPreference", "ANY")))
                    .isTrue();
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"),
                    with(LISTING, "tenantPreference", "BACHELORS"))).isTrue();
            assertThat(matches(Map.of("tenantPreference", "BACHELORS"),
                    with(LISTING, "tenantPreference", "FAMILY"))).isFalse();
            assertThat(matches(Map.of("tenantPreference", "ANY"), with(LISTING, "tenantPreference", "FAMILY")))
                    .isTrue();
        }

        @Test
        @DisplayName("amenities: ALL must be present")
        void amenitiesAll() {
            Map<String, Object> l = with(LISTING, "amenities", List.of("LIFT", "POWER_BACKUP", "GYM"));
            assertThat(matches(Map.of("amenities", List.of("LIFT", "GYM")), l)).isTrue();
            assertThat(matches(Map.of("amenities", List.of("LIFT", "SWIMMING_POOL")), l)).isFalse();
            assertThat(matches(Map.of("amenities", List.of("LIFT")))).isFalse();
        }

        @Test
        @DisplayName("possession status and facing match any of the given")
        void possessionAndFacing() {
            Map<String, Object> l = with(LISTING, "possessionStatus", "READY_TO_MOVE", "facing", "EAST");
            assertThat(matches(Map.of("possessionStatuses", List.of("READY_TO_MOVE")), l)).isTrue();
            assertThat(matches(Map.of("possessionStatuses", List.of("UNDER_CONSTRUCTION")), l)).isFalse();
            assertThat(matches(Map.of("facings", List.of("NORTH", "EAST")), l)).isTrue();
            assertThat(matches(Map.of("facings", List.of("NORTH")), l)).isFalse();
        }
    }

    @Test
    @DisplayName("a realistic search: every filter has to agree")
    void combined() {
        Map<String, Object> c = Map.of(
                "city", "Bengaluru",
                "localitySlugs", List.of("koramangala-bengaluru"),
                "listingType", "RENT",
                "propertyTypes", List.of("APARTMENT"),
                "bedrooms", List.of(2, 3),
                "minPrice", 20000,
                "maxPrice", 35000,
                "furnishing", List.of("SEMI_FURNISHED", "FULLY_FURNISHED"));

        assertThat(matches(c)).isTrue();
        assertThat(matches(c, with(LISTING, "price", 36000))).isFalse();
        assertThat(matches(c, with(LISTING, "bedrooms", 1))).isFalse();
        assertThat(matches(c, with(LISTING, "furnishing", "UNFURNISHED"))).isFalse();
        assertThat(matches(c, with(LISTING, "listingType", "SALE"))).isFalse();
    }

    @Test
    @DisplayName("recency filters are satisfied by a listing that has just gone live")
    void recencyIgnored() {
        assertThat(matches(Map.of("newInLastDays", 1, "publishedAfter", "2020-01-01T00:00:00Z"))).isTrue();
        assertThat(InstantAlertMatcher.supports(criteria(Map.of("newInLastDays", 1)))).isTrue();
    }

    @Nested
    class Supports {

        @Test
        @DisplayName("the common filters are all evaluable here")
        void commonFiltersSupported() {
            assertThat(InstantAlertMatcher.supports(criteria(with(Map.of(),
                    "city", "Bengaluru", "localitySlugs", List.of("x"), "listingType", "RENT",
                    "propertyTypes", List.of("APARTMENT"), "bedrooms", List.of(2), "minPrice", 1, "maxPrice", 2,
                    "furnishing", List.of("SEMI_FURNISHED"), "amenities", List.of("LIFT"),
                    "tenantPreference", "FAMILY", "sort", "PRICE_ASC", "page", 0, "size", 20)))).isTrue();
        }

        @ParameterizedTest(name = "{0} defers to the scheduled sweep")
        @ValueSource(strings = { "q", "lat", "lon", "radiusKm", "topLeftLat", "bottomRightLon", "notGroundFloor",
                "notTopFloor", "minFloor", "maxFloor", "availableBy" })
        void unsupportedFilters(String field) {
            Object value = switch (field) {
                case "q" -> "sea facing";
                case "notGroundFloor", "notTopFloor" -> true;
                case "availableBy" -> "2027-01-01";
                case "minFloor", "maxFloor" -> 2;
                default -> 12.9;
            };
            assertThat(InstantAlertMatcher.supports(criteria(Map.of(field, value))))
                    .as("approximating %s in memory would alert on listings search would not show", field)
                    .isFalse();
        }

        @Test
        @DisplayName("blank free text is not a text query")
        void blankTextSupported() {
            assertThat(InstantAlertMatcher.supports(criteria(Map.of("q", "   ")))).isTrue();
        }
    }
}
