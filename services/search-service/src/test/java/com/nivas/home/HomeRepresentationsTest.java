package com.nivas.home;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.nivas.home.dto.HomeDtos.CityRef;
import com.nivas.home.dto.HomeDtos.HomePage;
import com.nivas.home.dto.HomeDtos.HomeSection;

import tools.jackson.databind.json.JsonMapper;

/** W3-QA1-BE2-3: the home page validators. The token-only difference is covered by PromotedServeIT. */
class HomeRepresentationsTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-17T10:00:00.250Z"));
    private final Clock clock = new Clock() {
        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    };
    private final HomeRepresentations representations = new HomeRepresentations(JsonMapper.builder().build(), clock);

    private static HomePage page(String slug, String sectionTitle) {
        return new HomePage(new CityRef(slug, "City"), false,
                List.of(new HomeSection("trending", sectionTitle, "ORGANIC", List.of())));
    }

    @Test
    void theSameContentIsServedAgainWithTheSameValidators() {
        HomeRepresentations.Served first = representations.serve(page("pune", "Trending"));
        assertThat(first.etag()).startsWith("\"home-").endsWith("\"");
        assertThat(first.lastModified()).isEqualTo(Instant.parse("2026-12-17T10:00:00Z"));

        now.set(now.get().plusSeconds(90));
        HomeRepresentations.Served again = representations.serve(page("pune", "Trending"));
        assertThat(again).isSameAs(first);
    }

    @Test
    void newContentGetsANewEtagAndLastModified() {
        HomeRepresentations.Served first = representations.serve(page("pune", "Trending"));
        now.set(now.get().plusSeconds(90));
        HomeRepresentations.Served changed = representations.serve(page("pune", "Trending now"));
        assertThat(changed.etag()).isNotEqualTo(first.etag());
        assertThat(changed.lastModified()).isAfter(first.lastModified());
        assertThat(changed.page().sections().get(0).title()).isEqualTo("Trending now");
    }

    @Test
    void aNewTokenPeriodGetsANewEtagSoCachedTokensAreRefreshed() {
        HomeRepresentations.Served first = representations.serve(page("pune", "Trending"));
        now.set(now.get().plus(HomeRepresentations.TOKEN_PERIOD));
        HomeRepresentations.Served next = representations.serve(page("pune", "Trending"));
        assertThat(next.etag()).isNotEqualTo(first.etag());
        assertThat(next).isNotSameAs(first);
    }

    @Test
    void citiesAreKeptApartAndAnUncheckedCityIsNotRemembered() {
        HomeRepresentations.Served pune = representations.serve(page("pune", "Trending"));
        HomeRepresentations.Served goa = representations.serve(page("goa", "Trending"));
        assertThat(goa.etag()).isNotEqualTo(pune.etag());

        HomePage unchecked = new HomePage(new CityRef("nowhere", "Nowhere"), false, List.of(), true);
        HomeRepresentations.Served once = representations.serve(unchecked);
        HomeRepresentations.Served twice = representations.serve(unchecked);
        assertThat(twice.etag()).isEqualTo(once.etag());
        assertThat(twice).isNotSameAs(once);
    }
}
