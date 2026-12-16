package com.nivas.listingref;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.placement.domain.Surface;

/** The replica keeps the slugs checkout books by (BE2-14). */
class ListingRefTest {

    @Test
    void keepsTheCitySlugListingServiceSends() {
        ListingRef ref = new ListingRef(UUID.randomUUID());
        assertThat(ref.apply(snapshot("New Delhi", "delhi", "delhi-saket"))).isTrue();
        assertThat(ref.getCitySlug()).isEqualTo("delhi");
        assertThat(ref.getLocalitySlug()).isEqualTo("delhi-saket");
    }

    @Test
    void derivesTheCitySlugUntilListingServiceSendsIt() {
        ListingRef ref = new ListingRef(UUID.randomUUID());
        ref.apply(snapshot("New Delhi", null, "new-delhi-saket"));
        assertThat(ref.getCitySlug()).isEqualTo("new-delhi");

        ListingRef blank = new ListingRef(UUID.randomUUID());
        blank.apply(snapshot("  Navi  Mumbai ", " ", null));
        assertThat(blank.getCitySlug()).isEqualTo("navi-mumbai");

        ListingRef none = new ListingRef(UUID.randomUUID());
        none.apply(snapshot(null, null, null));
        assertThat(none.getCitySlug()).isNull();
    }

    @Test
    void scopeKeysAreSlugsForScopedSurfacesOnly() {
        assertThat(Surface.SEARCH_TOP.scopeKey("New Delhi")).isEqualTo("new-delhi");
        assertThat(Surface.CITY_HOME_HERO.scopeKey(" Bengaluru ")).isEqualTo("bengaluru");
        assertThat(Surface.LOCALITY_TOP.scopeKey("bengaluru-koramangala")).isEqualTo("bengaluru-koramangala");
        assertThat(Surface.SEARCH_TOP.scopeKey(null)).isEmpty();
        assertThat(Surface.ALERT_EMAIL.scopeKey("bengaluru")).isEmpty();
        assertThat(Surface.NATIONAL_HOME_HERO.scopeKey(null)).isEmpty();
    }

    private static ListingSnapshot snapshot(String city, String citySlug, String localitySlug) {
        Instant now = Instant.now();
        return new ListingSnapshot(UUID.randomUUID(), 1, UUID.randomUUID(), PropertyStatus.ACTIVE,
                "A home", null, ListingType.RENT, PropertyType.APARTMENT, null, null, null, null,
                List.of(), (short) 2, null, null, null, null, null, null, null,
                new BigDecimal("30000"), null, null, null, null, false,
                null, localitySlug, null, city, null, null, null, null, null,
                null, false, 0L, 0, null, 0,
                null, now, null, now, now,
                null, null, citySlug, null, null, null, null, false);
    }
}
