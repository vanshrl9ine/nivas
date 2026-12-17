package com.nivas.catalog;

import java.math.BigDecimal;
import java.math.RoundingMode;

import com.nivas.catalog.domain.Property;
import com.nivas.contracts.listing.AddressVisibility;

/**
 * What a public payload may say about where a listing is (F-27): with a PRIVATE
 * address no address line and coordinates to 2 decimal places (about 1 km);
 * with a PUBLIC one the address line and 3 decimal places (about 100 m).
 *
 * <p>Listings stored before BE1-16 took PRIVATE for owners and PUBLIC for agents (V12).
 */
public record PublicLocation(AddressVisibility addressVisibility, String addressLine, Double latitude,
        Double longitude) {

    public static PublicLocation of(Property property) {
        AddressVisibility visibility = property.getAddressVisibility() == AddressVisibility.PUBLIC
                ? AddressVisibility.PUBLIC : AddressVisibility.PRIVATE;
        int scale = visibility == AddressVisibility.PUBLIC ? 3 : 2;
        return new PublicLocation(visibility,
                visibility == AddressVisibility.PUBLIC ? property.getAddressLine() : null,
                round(property.getLatitude(), scale), round(property.getLongitude(), scale));
    }

    static Double round(Double value, int scale) {
        return value == null ? null
                : BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }
}
