package com.nivas.promoted;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.nivas.promoted.PromotedFill.Candidate;
import com.nivas.promoted.PromotedFill.Filled;
import com.nivas.web.SearchApiException;

/** Fill order, caps, de-duplication and rotation (PL-6, PL-7; §A4.4), without any service. */
class PromotedRotationTest {

    private final Random random = new Random(42);

    @Test
    void localityTopFillsFirstThenSearchTopUpToThree() {
        List<Candidate> locality = candidates("LOCALITY_TOP", 2);
        List<Candidate> search = candidates("SEARCH_TOP", 3);
        for (int i = 0; i < 50; i++) {
            Filled filled = PromotedFill.fill(locality, search, List.of(), List.of(), random);
            assertThat(filled.top()).hasSize(3);
            assertThat(filled.top().subList(0, 2)).containsExactlyInAnyOrderElementsOf(locality);
            assertThat(search).contains(filled.top().get(2));
        }
    }

    @Test
    void aListingIsShownOnceAcrossTheResponse() {
        UUID shared = UUID.randomUUID();
        Candidate localityCard = new Candidate("LOCALITY_TOP", UUID.randomUUID(), shared, "c-l");
        Candidate searchCard = new Candidate("SEARCH_TOP", UUID.randomUUID(), shared, "c");
        Candidate sideShared = new Candidate("SEARCH_SIDEBAR", UUID.randomUUID(), shared, "c");
        Candidate sideOther = new Candidate("SEARCH_SIDEBAR", UUID.randomUUID(), UUID.randomUUID(), "c");
        for (int i = 0; i < 50; i++) {
            Filled filled = PromotedFill.fill(List.of(localityCard), List.of(searchCard),
                    List.of(sideShared, sideOther), List.of(), random);
            assertThat(filled.top()).containsExactly(localityCard);
            assertThat(filled.sidebar()).containsExactly(sideOther);
        }
        // Only the shared listing for the sidebar: nothing, never a repeat.
        Filled filled = PromotedFill.fill(List.of(localityCard), List.of(), List.of(sideShared), List.of(), random);
        assertThat(filled.sidebar()).isEmpty();
    }

    @Test
    void sidebarHoldsOneAndTheRailTwo() {
        Filled filled = PromotedFill.fill(List.of(), List.of(), candidates("SEARCH_SIDEBAR", 3),
                candidates("SIMILAR_RAIL", 4), random);
        assertThat(filled.sidebar()).hasSize(1);
        assertThat(filled.rail()).hasSize(2);
        assertThat(PromotedFill.fill(List.of(), List.of(), List.of(), List.of(), random)).isEqualTo(Filled.EMPTY);
    }

    @Test
    void everyOrderIsReachableAndRoughlyEquallyLikely() {
        List<String> items = List.of("a", "b", "c");
        Map<List<String>, Integer> seen = new HashMap<>();
        IntStream.range(0, 6000).forEach(i -> seen.merge(PromotedFill.shuffled(items, random), 1, Integer::sum));
        assertThat(seen).hasSize(6);
        // Each of the 6 orders expected 1000 times; Fisher–Yates has no bias.
        assertThat(seen.values()).allSatisfy(count -> assertThat(count).isBetween(850, 1150));
        assertThat(items).containsExactly("a", "b", "c");
    }

    @Test
    void twentyResponsesRotateTheFirstSlot() {
        List<Candidate> three = candidates("SEARCH_TOP", 3);
        Set<UUID> firsts = new HashSet<>();
        Set<List<Candidate>> orders = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            List<Candidate> top = PromotedFill.fill(List.of(), three, List.of(), List.of(), random).top();
            firsts.add(top.get(0).listingId());
            orders.add(top);
        }
        assertThat(orders).hasSizeGreaterThanOrEqualTo(2);
        assertThat(firsts).hasSize(3);
    }

    @Test
    void surfacesParseStrictly() {
        assertThat(PromotedSurface.parse("LOCALITY_TOP, SEARCH_TOP,SEARCH_SIDEBAR"))
                .containsExactly(PromotedSurface.LOCALITY_TOP, PromotedSurface.SEARCH_TOP,
                        PromotedSurface.SEARCH_SIDEBAR);
        for (String bad : new String[] { null, "", " , ", "ALERT_EMAIL", "CITY_HOME_HERO", "NATIONAL_HOME_HERO",
                "search_top", "SEARCH_BOTTOM" }) {
            assertThatThrownBy(() -> PromotedSurface.parse(bad)).as("%s", bad)
                    .isInstanceOf(SearchApiException.class)
                    .extracting(ex -> ((SearchApiException) ex).getCode()).isEqualTo("invalid_parameter");
        }
        assertThat(PromotedSurface.SEARCH_SIDEBAR.creativeSlot(1)).isEqualTo("search_sidebar_1");
    }

    private static List<Candidate> candidates(String surface, int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> new Candidate(surface, UUID.randomUUID(), UUID.randomUUID(), "scope"))
                .toList();
    }
}
