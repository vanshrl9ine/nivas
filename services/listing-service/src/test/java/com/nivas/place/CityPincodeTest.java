package com.nivas.place;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** F-14 (BE1-17): which PIN codes a city's listings may use. */
class CityPincodeTest {

    private static PlaceDirectory.City city(List<String> prefixes) {
        return new PlaceDirectory.City(UUID.randomUUID(), "bengaluru", "Bengaluru", "Karnataka", 12.97, 77.59, true,
                prefixes);
    }

    @Test
    void aPinCodeMustStartWithOneOfTheCitysPrefixes() {
        PlaceDirectory.City bengaluru = city(List.of("560", "561", "562"));

        assertThat(bengaluru.acceptsPincode("560034")).isTrue();
        assertThat(bengaluru.acceptsPincode("562157")).isTrue();
        assertThat(bengaluru.acceptsPincode(" 560034 ")).isTrue();
        assertThat(bengaluru.acceptsPincode("366607")).isFalse();
        assertThat(bengaluru.acceptsPincode("400050")).isFalse();
    }

    @Test
    void noPinCodeOrNoPrefixesIsNothingToCheck() {
        assertThat(city(List.of("560")).acceptsPincode(null)).isTrue();
        assertThat(city(List.of("560")).acceptsPincode(" ")).isTrue();
        assertThat(city(List.of()).acceptsPincode("366607")).isTrue();
        assertThat(city(null).pincodePrefixes()).isEmpty();
    }
}
