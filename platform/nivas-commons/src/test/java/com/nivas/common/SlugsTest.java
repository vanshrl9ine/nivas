package com.nivas.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;

class SlugsTest {

    @ParameterizedTest(name = "[{0}] -> [{1}]")
    @DisplayName("slugify table")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            Koramangala                         | koramangala
            HSR Layout                          | hsr-layout
            Bandra West                         | bandra-west
            '  Whitefield  '                    | whitefield
            Electronic City Phase 1             | electronic-city-phase-1
            Café Coffee                         | cafe-coffee
            São Tomé                            | sao-tome
            Ñandú                               | nandu
            İstanbul                            | istanbul
            Rock & Roll                         | rock-and-roll
            A&B                                 | a-and-b
            Children's Park                     | childrens-park
            Children’s Park                     | childrens-park
            O'Brien Road                        | obrien-road
            ---Hyphens---everywhere---          | hyphens-everywhere
            Sector 18/2, Block-C                | sector-18-2-block-c
            Koramangala—5th Block               | koramangala-5th-block
            ＫＯＲＡＭＡＮＧＡＬＡ ５                 | koramangala-5
            मुंबई Mumbai                         | mumbai
            Straße                              | strae
            UPPER lower 123                     | upper-lower-123
            """)
    void slugify(String input, String expected) {
        String slug = Slugs.slugify(input);
        assertThat(slug).isEqualTo(expected);
        assertThat(Slugs.isSlug(slug)).isTrue();
    }

    @Test
    @DisplayName("empty, blank, null or all-non-ASCII input gives the fallback, itself slugified")
    void fallback() {
        assertThat(Slugs.slugify(null, "Apartment")).isEqualTo("apartment");
        assertThat(Slugs.slugify("", "studio-apartment")).isEqualTo("studio-apartment");
        assertThat(Slugs.slugify("   ", "x")).isEqualTo("x");
        assertThat(Slugs.slugify("!!!", "Residential Plot")).isEqualTo("residential-plot");
        assertThat(Slugs.slugify("कोरमंगला", "apartment")).isEqualTo("apartment");
        assertThat(Slugs.slugify("कोरमंगला")).isEmpty();
        assertThat(Slugs.slugify("Koramangala", "apartment")).isEqualTo("koramangala");
    }

    @Test
    @DisplayName("at most 80 characters, cut at the last hyphen; one over-long word is cut hard")
    void length() {
        String words = "alpha-bravo-charlie-delta-echo-foxtrot-golf-hotel-india-juliett-kilo-lima-mike-november";
        assertThat(words.length()).isGreaterThan(80);

        String cut = Slugs.slugify(words.replace('-', ' '));
        assertThat(cut).isEqualTo("alpha-bravo-charlie-delta-echo-foxtrot-golf-hotel-india-juliett-kilo-lima-mike");
        assertThat(cut.length()).isLessThanOrEqualTo(80);

        // Exactly at a word boundary: the 80 characters before the hyphen are kept whole.
        String eighty = "a".repeat(39) + "-" + "b".repeat(40);
        assertThat(Slugs.slugify(eighty + "-tail")).isEqualTo(eighty);
        assertThat(Slugs.slugify(eighty)).isEqualTo(eighty);

        assertThat(Slugs.slugify("x".repeat(100))).hasSize(80);
    }

    @Test
    @DisplayName("isSlug")
    void isSlug() {
        assertThat(Slugs.isSlug("bengaluru-koramangala")).isTrue();
        assertThat(Slugs.isSlug("a1")).isTrue();
        assertThat(Slugs.isSlug("Bengaluru")).isFalse();
        assertThat(Slugs.isSlug("-a")).isFalse();
        assertThat(Slugs.isSlug("a--b")).isFalse();
        assertThat(Slugs.isSlug("a_b")).isFalse();
        assertThat(Slugs.isSlug("")).isFalse();
        assertThat(Slugs.isSlug(null)).isFalse();
        assertThat(Slugs.isSlug("a".repeat(81))).isFalse();
    }

    @ParameterizedTest(name = "{0} {1} {2} {3} {4} -> {5}")
    @DisplayName("listing slug table (backlog 3.2)")
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
            3    | INDEPENDENT_HOUSE | SALE | koramangala | bengaluru | 3-bhk-independent-house-for-sale-in-koramangala-bengaluru
            2    | APARTMENT         | RENT | bandra-west | mumbai    | 2-bhk-apartment-for-rent-in-bandra-west-mumbai
            4    | VILLA             | SALE | null        | gurugram  | 4-bhk-villa-for-sale-in-gurugram
            3    | PENTHOUSE         | SALE | worli       | mumbai    | 3-bhk-penthouse-for-sale-in-worli-mumbai
            1    | STUDIO            | RENT | hsr-layout  | bengaluru | studio-apartment-for-rent-in-hsr-layout-bengaluru
            null | STUDIO            | RENT | hsr-layout  | bengaluru | studio-apartment-for-rent-in-hsr-layout-bengaluru
            null | PLOT              | SALE | sarjapur    | bengaluru | residential-plot-for-sale-in-sarjapur-bengaluru
            2    | PLOT              | SALE | sarjapur    | bengaluru | residential-plot-for-sale-in-sarjapur-bengaluru
            null | OFFICE            | RENT | baner       | pune      | office-space-for-rent-in-baner-pune
            null | SHOP              | SALE | null        | pune      | shop-for-sale-in-pune
            0    | APARTMENT         | RENT | baner       | pune      | apartment-for-rent-in-baner-pune
            null | APARTMENT         | RENT | baner       | pune      | apartment-for-rent-in-baner-pune
            2    | APARTMENT         | RENT | null        | null      | 2-bhk-apartment-for-rent
            2    | null              | RENT | baner       | pune      | 2-bhk-property-for-rent-in-baner-pune
            2    | APARTMENT         | null | baner       | pune      | 2-bhk-apartment-in-baner-pune
            """)
    void listingSlug(Integer bedrooms, PropertyType type, ListingType listingType, String locality, String city,
            String expected) {
        String slug = Slugs.listingSlug(bedrooms, type, listingType, locality, city);
        assertThat(slug).isEqualTo(expected);
        assertThat(Slugs.isSlug(slug)).isTrue();
    }

    @Test
    @DisplayName("listing slugs stay within 80 characters and accept the snapshot's short bedroom count")
    void listingSlugLimits() {
        String slug = Slugs.listingSlug((short) 3, PropertyType.INDEPENDENT_HOUSE, ListingType.SALE,
                "rajarajeshwari-nagar-ideal-homes-township-phase-two", "bengaluru");
        assertThat(slug).isEqualTo("3-bhk-independent-house-for-sale-in-rajarajeshwari-nagar-ideal-homes-township");
        assertThat(slug.length()).isLessThanOrEqualTo(80);
        assertThat(Slugs.listingSlug((Short) null, PropertyType.VILLA, ListingType.RENT, null, "goa"))
                .isEqualTo("villa-for-rent-in-goa");
    }

    @Test
    @DisplayName("every property type has type words")
    void typeWords() {
        for (PropertyType type : PropertyType.values()) {
            assertThat(Slugs.isSlug(Slugs.typeWords(type))).as(type.name()).isTrue();
        }
    }
}
