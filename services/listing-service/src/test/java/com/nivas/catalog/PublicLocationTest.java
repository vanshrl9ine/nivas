package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.catalog.domain.Property;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;

class PublicLocationTest {

    private static Property listing() {
        Property property = new Property(UUID.randomUUID(), "Bright 2 BHK near the metro", ListingType.RENT,
                PropertyType.APARTMENT, new BigDecimal("40000"), "Bengaluru", "Karnataka");
        property.updateLocation(null, "12, 80 Feet Road", "Bengaluru", "Karnataka", "560034", 12.9352, 77.6245);
        return property;
    }

    @Test
    void aNewListingIsPrivate() {
        PublicLocation location = PublicLocation.of(listing());

        assertThat(location.addressVisibility()).isEqualTo(AddressVisibility.PRIVATE);
        assertThat(location.addressLine()).isNull();
        assertThat(location.latitude()).isEqualTo(12.94);
        assertThat(location.longitude()).isEqualTo(77.62);
    }

    @Test
    void aPublicAddressIsShownToAboutAHundredMetres() {
        Property property = listing();
        property.setAddressVisibility(AddressVisibility.PUBLIC);

        PublicLocation location = PublicLocation.of(property);

        assertThat(location.addressVisibility()).isEqualTo(AddressVisibility.PUBLIC);
        assertThat(location.addressLine()).isEqualTo("12, 80 Feet Road");
        assertThat(location.latitude()).isEqualTo(12.935);
        assertThat(location.longitude()).isEqualTo(77.625);
    }

    @Test
    void changingVisibilityIsSomethingSearchMustSee() {
        Property property = listing();
        assertThat(property.getAddressVisibility()).isEqualTo(AddressVisibility.PRIVATE);

        property.setAddressVisibility(AddressVisibility.PUBLIC);

        assertThat(property.needsReindex()).isTrue();
    }
}
