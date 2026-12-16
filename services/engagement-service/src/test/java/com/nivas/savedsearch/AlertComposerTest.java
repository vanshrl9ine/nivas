package com.nivas.savedsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.nivas.common.SignedTokens;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.listingref.TestListings;
import com.nivas.savedsearch.domain.AlertFrequency;
import com.nivas.savedsearch.domain.SavedSearch;

/** BE3-10: what a saved-search alert asks notification-service to show. */
class AlertComposerTest {

    private final ListingRefRepository replica = mock(ListingRefRepository.class);
    private final SignedTokens tokens = SignedTokens.withDevSecrets(Clock.systemUTC());
    private final AlertComposer composer = new AlertComposer(replica, tokens);
    private final UUID user = UUID.randomUUID();
    private final SavedSearch saved = saved();

    @Test
    void showsAtMostSixHomesWithLinksPricesAndBadges() {
        List<AlertMatch> matches = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            matches.add(new AlertMatch(UUID.randomUUID(), "Home " + i, BigDecimal.valueOf(42_000), "Indiranagar",
                    "Bengaluru", (short) 2, "RENT", "https://media.nivas.test/l/" + i + "/cover.jpg",
                    i == 1 ? BigDecimal.valueOf(5) : BigDecimal.ZERO, "NV" + i + "AAAAAA"));
        }

        Map<String, String> params = composer.compose(saved, TestListings.criteria(Map.of("city", "Bengaluru",
                "listingType", "RENT", "bedrooms", List.of(2), "maxPrice", 45000)), matches, 23L);

        assertThat(params).containsEntry("matchCount", "8").containsEntry("totalCount", "23")
                .containsEntry("savedSearchName", "2 BHK rent Bengaluru").containsEntry("manageUrl", "/saved-searches")
                .containsEntry("searchUrl", "/search?city=Bengaluru&listingType=RENT&bedrooms=2&maxPrice=45000")
                .containsEntry("homes.0.ref", "NV0AAAAAA").containsEntry("homes.0.title", "Home 0")
                .containsEntry("homes.0.price", "₹42,000/month").containsEntry("homes.0.bedrooms", "2 BHK")
                .containsEntry("homes.0.locality", "Indiranagar, Bengaluru").containsEntry("homes.0.badge", "New")
                .containsEntry("homes.1.badge", "Price reduced").containsKey("homes.5.ref")
                .doesNotContainKey("homes.6.ref");
        // No user id anywhere, the token included.
        assertThat(params.values()).noneMatch(v -> v.contains(user.toString()));
        assertThat(tokens.verify(SignedTokens.UNSUBSCRIBE, params.get("unsubscribeToken")).orElseThrow())
                .containsEntry("s", saved.getId().toString()).doesNotContainKey("r");
    }

    @Test
    void searchMatchesTakeTheirRefFromTheReplica() {
        UUID id = UUID.randomUUID();
        ListingRef ref = TestListings.ref(TestListings.with(TestListings.listing(id), "ref", "NVK2Q9XA",
                "coverImageUrl", "https://media.nivas.test/l/x/cover.jpg?sig=abc"));
        when(replica.findByIdIn(List.of(id))).thenReturn(List.of(ref));

        Map<String, String> params = composer.compose(saved, null,
                List.of(new AlertMatch(id, "From search", BigDecimal.valueOf(30_000), "Koramangala", "Bengaluru")),
                null);

        assertThat(params).containsEntry("homes.0.ref", "NVK2Q9XA").containsEntry("homes.0.price", "₹30,000/month")
                // A signed or per-request image URL is not a listing photo we can embed (T-06).
                .doesNotContainKeys("homes.0.imageUrl", "totalCount", "searchUrl");
    }

    @Test
    void pricesReadTheIndianWay() {
        assertThat(AlertComposer.price(BigDecimal.valueOf(45_000), "RENT")).isEqualTo("₹45,000/month");
        assertThat(AlertComposer.price(BigDecimal.valueOf(8_500_000), "SALE")).isEqualTo("₹85 L");
        assertThat(AlertComposer.price(BigDecimal.valueOf(12_500_000), "SALE")).isEqualTo("₹1.25 Cr");
        assertThat(AlertComposer.price(BigDecimal.valueOf(95_000), "SALE")).isEqualTo("₹95,000");
        assertThat(AlertComposer.price(null, "RENT")).isNull();
        assertThat(AlertComposer.grouped(BigDecimal.valueOf(1_234_567))).isEqualTo("12,34,567");
    }

    @Test
    void aCityOnlySearchLinksToThatCity() {
        assertThat(AlertComposer.searchPath(TestListings.criteria(Map.of("city", "Jaipur"))))
                .isEqualTo("/search?city=Jaipur");
    }

    private SavedSearch saved() {
        SavedSearch s = new SavedSearch(user, "2 BHK rent Bengaluru", "{}", AlertFrequency.INSTANT);
        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
        return s;
    }
}
