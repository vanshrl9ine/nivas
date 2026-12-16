package com.nivas.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.nivas.placement.domain.Surface;

/**
 * How {@code NIVAS_PLACEMENT_SURFACES_LIVE} and {@code NIVAS_EMAIL_PROVIDER}
 * are read: the values ops will actually type, bound the way Spring binds them
 * at start-up.
 */
class PlacementPropertiesTest {

    private static PlacementProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("nivas.placements", PlacementProperties.class);
    }

    @Test
    void theDefaultIsTheThreeHomeSurfacesAndLoggedEmail() {
        PlacementProperties properties = bind(Map.of());

        assertThat(properties.surfacesLive()).containsExactlyInAnyOrder(
                Surface.CITY_HOME_HERO, Surface.CITY_HOME_FEATURED, Surface.NATIONAL_HOME_HERO);
        assertThat(properties.emailChannelLive()).isFalse();
        for (Surface surface : Set.of(Surface.SEARCH_TOP, Surface.LOCALITY_TOP, Surface.SEARCH_SIDEBAR,
                Surface.SIMILAR_RAIL, Surface.ALERT_EMAIL)) {
            assertThat(properties.isLive(surface)).as("%s", surface).isFalse();
        }
        assertThat(properties.allLive(Set.of())).as("a listing pack books no surface").isTrue();
    }

    @Test
    void aCommaListIsReadWithSpacesAndAnyCase() {
        PlacementProperties properties = bind(Map.of(
                "nivas.placements.surfaces-live", " search_top , Locality_Top,CITY_HOME_HERO "));

        assertThat(properties.surfacesLive()).containsExactlyInAnyOrder(
                Surface.SEARCH_TOP, Surface.LOCALITY_TOP, Surface.CITY_HOME_HERO);
        assertThat(properties.allLive(Set.of(Surface.SEARCH_TOP))).isTrue();
        assertThat(properties.allLive(Set.of(Surface.CITY_HOME_HERO, Surface.CITY_HOME_FEATURED)))
                .as("every surface of a package must be live").isFalse();
    }

    @Test
    void alertEmailNeedsRealEmailAsWell() {
        assertThat(bind(Map.of("nivas.placements.surfaces-live", "ALERT_EMAIL",
                "nivas.placements.email-provider", "logging")).isLive(Surface.ALERT_EMAIL)).isFalse();
        assertThat(bind(Map.of("nivas.placements.surfaces-live", "ALERT_EMAIL",
                "nivas.placements.email-provider", " SMTP ")).isLive(Surface.ALERT_EMAIL)).isTrue();
        assertThat(bind(Map.of("nivas.placements.surfaces-live", "SEARCH_TOP",
                "nivas.placements.email-provider", "smtp")).isLive(Surface.ALERT_EMAIL))
                .as("real email alone does not put the surface on sale").isFalse();
    }

    @Test
    void anEmptyListPutsNoSurfaceOnSale() {
        PlacementProperties properties = bind(Map.of("nivas.placements.surfaces-live", ""));
        assertThat(properties.surfacesLive()).isEmpty();
        assertThat(properties.isLive(Surface.CITY_HOME_HERO)).isFalse();
    }

    @Test
    void anUnknownSurfaceFailsStartUpRatherThanBeingIgnored() {
        assertThatThrownBy(() -> bind(Map.of("nivas.placements.surfaces-live", "SEARCH_TOP,SEARCH_BOTTOM")))
                .isInstanceOf(BindException.class);
    }
}
