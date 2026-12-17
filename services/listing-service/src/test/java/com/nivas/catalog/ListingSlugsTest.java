package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.nivas.catalog.domain.Locality;
import com.nivas.catalog.domain.Property;
import com.nivas.common.Slugs;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.place.PlaceDirectory;

/** §3.2: the slug is computed from structured fields, never the title. */
class ListingSlugsTest {

    private static final PlaceDirectory.City BENGALURU = new PlaceDirectory.City(UUID.randomUUID(), "bengaluru",
            "Bengaluru", "Karnataka", 12.97, 77.59, true, List.of("560", "561", "562"));
    private static final PlaceDirectory.Locality KORAMANGALA = new PlaceDirectory.Locality(UUID.randomUUID(),
            "bengaluru-koramangala", "koramangala", "Koramangala", BENGALURU.id(), "bengaluru", "Bengaluru",
            "Karnataka", 12.9352, 77.6245);

    static Stream<Arguments> everyCombination() {
        List<Arguments> rows = new ArrayList<>();
        for (PropertyType type : PropertyType.values()) {
            for (ListingType listing : ListingType.values()) {
                for (boolean withLocality : new boolean[] { true, false }) {
                    for (Short bedrooms : new Short[] { null, 0, 2 }) {
                        rows.add(Arguments.of(type, listing, withLocality, bedrooms));
                    }
                }
            }
        }
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} {1} locality={2} bedrooms={3}")
    @MethodSource("everyCombination")
    @DisplayName("every type x rent/sale x locality x bedrooms")
    void table(PropertyType type, ListingType listing, boolean withLocality, Short bedrooms) {
        Property property = listing(type, listing, bedrooms, withLocality);

        String slug = ListingSlugs.identity(property, directory()).slug();

        boolean bhk = bedrooms != null && bedrooms > 0 && type != PropertyType.STUDIO && type != PropertyType.PLOT
                && type != PropertyType.OFFICE && type != PropertyType.SHOP;
        String expected = (bhk ? bedrooms + "-bhk-" : "") + words(type) + "-for-"
                + (listing == ListingType.RENT ? "rent" : "sale") + "-in-"
                + (withLocality ? "koramangala-" : "") + "bengaluru";
        assertThat(slug).isEqualTo(expected);
        assertThat(Slugs.isSlug(slug)).isTrue();
    }

    @Test
    @DisplayName("the title never reaches the slug: 'Spacious 3 BHK' with bedrooms=2 is a 2 BHK")
    void titleIsIgnored() {
        Property property = new Property(UUID.randomUUID(), "Spacious 3 BHK villa & garden, Koramangala!",
                ListingType.RENT, PropertyType.APARTMENT, new BigDecimal("50000"), "Bengaluru", "Karnataka");
        property.updateLayout((short) 2, null, null, null, null, null, null, null, null);

        assertThat(ListingSlugs.identity(property, directory()).slug())
                .isEqualTo("2-bhk-apartment-for-rent-in-bengaluru");
    }

    @Test
    @DisplayName("examples from the contract")
    void contractExamples() {
        Property house = listing(PropertyType.INDEPENDENT_HOUSE, ListingType.SALE, (short) 3, true);
        assertThat(ListingSlugs.identity(house, directory()).slug())
                .isEqualTo("3-bhk-independent-house-for-sale-in-koramangala-bengaluru");

        Property studio = listing(PropertyType.STUDIO, ListingType.RENT, (short) 1, false);
        assertThat(ListingSlugs.identity(studio, directory()).slug())
                .isEqualTo("studio-apartment-for-rent-in-bengaluru");
    }

    @Test
    @DisplayName("a city outside the registry falls back to its slugified name, accents and & included")
    void unknownCityFallsBack() {
        PlaceDirectory places = mock(PlaceDirectory.class);
        when(places.findActiveCity(anyString())).thenReturn(Optional.empty());
        when(places.locality(any())).thenReturn(Optional.of(KORAMANGALA));
        Property property = new Property(UUID.randomUUID(), "Flat near the lake", ListingType.RENT,
                PropertyType.APARTMENT, new BigDecimal("20000"), "Śrīnagar & Gänderbal", "Jammu and Kashmir");
        property.updateLayout((short) 2, null, null, null, null, null, null, null, null);
        property.updateLocation(new Locality("bengaluru-koramangala", "Koramangala", "Bengaluru", "Karnataka",
                null, null), null, "Śrīnagar & Gänderbal", "Jammu and Kashmir", null, null, null);

        ListingSlugs.Identity identity = ListingSlugs.identity(property, places);

        assertThat(identity.citySlug()).isEqualTo("srinagar-and-ganderbal");
        // The locality belongs to another city, so it is left out.
        assertThat(identity.localityUrlSlug()).isNull();
        assertThat(identity.slug()).isEqualTo("2-bhk-apartment-for-rent-in-srinagar-and-ganderbal");
    }

    @Test
    @DisplayName("at most 80 characters, cut at a hyphen")
    void longSlugsAreCut() {
        PlaceDirectory.Locality longOne = new PlaceDirectory.Locality(UUID.randomUUID(), "bengaluru-x",
                "electronic-city-phase-two-industrial-area-extension-second-stage-east", "Long",
                BENGALURU.id(), "bengaluru", "Bengaluru", "Karnataka", null, null);
        PlaceDirectory places = directory();
        when(places.locality(any())).thenReturn(Optional.of(longOne));

        String slug = ListingSlugs.identity(listing(PropertyType.INDEPENDENT_HOUSE, ListingType.SALE,
                (short) 4, true), places).slug();

        assertThat(slug.length()).isLessThanOrEqualTo(Slugs.MAX_LENGTH);
        assertThat(Slugs.isSlug(slug)).isTrue();
        assertThat(slug).startsWith("4-bhk-independent-house-for-sale-in-electronic-city");
    }

    @Test
    @DisplayName("title and price edits keep the slug; locality and BHK changes move it; the ref stays")
    void whatMovesTheSlug() {
        PlaceDirectory places = directory();
        Property property = listing(PropertyType.APARTMENT, ListingType.RENT, (short) 2, true);
        property.assignPublicRef("k7m2x9qa");
        ListingSlugs.Identity before = ListingSlugs.identity(property, places);

        property.updateBasics("A completely different title", "new words", PropertyType.APARTMENT,
                ListingType.RENT);
        property.updatePricing(new BigDecimal("99000"), null, null, true);
        assertThat(ListingSlugs.identity(property, places)).isEqualTo(before);

        property.updateLayout((short) 3, null, null, null, null, null, null, null, null);
        ListingSlugs.Identity bigger = ListingSlugs.identity(property, places);
        assertThat(bigger.slug()).isEqualTo("3-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(bigger.ref()).isEqualTo("k7m2x9qa");

        property.updateLocation(null, null, "Bengaluru", "Karnataka", null, null, null);
        ListingSlugs.Identity cityOnly = ListingSlugs.identity(property, places);
        assertThat(cityOnly.slug()).isEqualTo("3-bhk-apartment-for-rent-in-bengaluru");
        assertThat(cityOnly.localityUrlSlug()).isNull();
        assertThat(cityOnly.ref()).isEqualTo("k7m2x9qa");
    }

    private static PlaceDirectory directory() {
        PlaceDirectory places = mock(PlaceDirectory.class);
        when(places.findActiveCity(anyString())).thenReturn(Optional.of(BENGALURU));
        when(places.locality(any())).thenReturn(Optional.of(KORAMANGALA));
        return places;
    }

    private static Property listing(PropertyType type, ListingType listing, Short bedrooms, boolean withLocality) {
        Property property = new Property(UUID.randomUUID(), "Any title at all", listing, type,
                new BigDecimal("30000"), "Bengaluru", "Karnataka");
        property.updateLayout(bedrooms, null, null, null, null, null, null, null, null);
        Locality locality = withLocality
                ? new Locality("bengaluru-koramangala", "Koramangala", "Bengaluru", "Karnataka", null, null)
                : null;
        property.updateLocation(locality, null, "Bengaluru", "Karnataka", null, null, null);
        return property;
    }

    private static String words(PropertyType type) {
        return switch (type) {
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
}
