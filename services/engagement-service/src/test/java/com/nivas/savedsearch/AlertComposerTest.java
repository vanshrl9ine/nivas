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
import com.nivas.savedsearch.sponsor.AlertSponsor;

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
                    i == 1 ? BigDecimal.valueOf(5) : BigDecimal.ZERO, "NV" + i + "AAAAAA", null));
        }

        Map<String, String> params = composer.compose(saved, TestListings.criteria(Map.of("city", "Bengaluru",
                "listingType", "RENT", "bedrooms", List.of(2), "maxPrice", 45000)), matches, 23L);

        assertThat(params).containsEntry("matchCount", "8").containsEntry("totalCount", "23")
                .containsEntry("savedSearchName", "2 BHK rent Bengaluru").containsEntry("manageUrl", "/saved-searches")
                .containsEntry("searchUrl", "/search?city=Bengaluru&listingType=RENT&bedrooms=2&maxPrice=45000")
                .containsEntry("homes.0.ref", "NV0AAAAAA").containsEntry("homes.0.title", "2 BHK Home for rent in Indiranagar, Bengaluru")
                .containsEntry("homes.0.price", "₹42,000/month").containsEntry("homes.0.bedrooms", "2 BHK")
                .containsEntry("homes.0.locality", "Indiranagar, Bengaluru").containsEntry("homes.0.badge", "New")
                .containsEntry("homes.1.badge", "Price reduced").containsKey("homes.5.ref")
                .doesNotContainKey("homes.6.ref");
        // No user id anywhere, the token included.
        assertThat(params.values()).noneMatch(v -> v.contains(user.toString()));
        assertThat(tokens.verify(SignedTokens.UNSUBSCRIBE, params.get("unsubscribeToken")).orElseThrow())
                .containsEntry("s", saved.getId().toString()).doesNotContainKey("r");
    }

    /** Review B3-W2-2: the seller's title is not shown; place names lose any contact details too. */
    @Test
    void homesAreNamedByTheGeneratedHeadlineNeverTheSellersTitle() {
        AlertMatch home = new AlertMatch(UUID.randomUUID(), "Call 98765 43210 now", BigDecimal.valueOf(9_500_000),
                "Whitefield", "Bengaluru", (short) 3, "SALE", null, null, "NVH1AAAAA", "INDEPENDENT_HOUSE");
        AlertMatch plot = new AlertMatch(UUID.randomUUID(), "ravi@mail.com", BigDecimal.valueOf(5_000_000),
                "Sarjapur ९८७६५४३२१०", "Bengaluru", (short) 2, "SALE", null, null, "NVH2AAAAA", "PLOT");

        Map<String, String> params = composer.compose(saved, null, List.of(home, plot), null);

        assertThat(params).containsEntry("headline", "3 BHK Independent House for sale in Whitefield, Bengaluru")
                .containsEntry("homes.0.title", "3 BHK Independent House for sale in Whitefield, Bengaluru")
                .containsEntry("homes.1.title", "Plot for sale in Bengaluru")
                .containsEntry("homes.1.locality", "Sarjapur [contact hidden], Bengaluru");
        assertThat(String.join(" ", params.values())).doesNotContain("98765").doesNotContain("ravi")
                .doesNotContain("९८७६");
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
    void theSponsorBecomesPromotionParamsWithBothTokensAndNoPersonalData() {
        UUID placement = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        AlertSponsor.Sponsor sponsor = new AlertSponsor.Sponsor(placement, listing, "NVP1AAAAA", "2-bhk-koramangala",
                "P1 home", "RENT", BigDecimal.valueOf(44_000), (short) 2, "Koramangala", "Bengaluru",
                "https://media.nivas.test/l/p1/cover.jpg?sig=1", "alert_email_1", "v1.e.sig", "v1.i.sig");

        Map<String, String> params = AlertComposer.promotion(sponsor);

        assertThat(params).containsEntry("promotion.surface", "ALERT_EMAIL")
                .containsEntry("promotion.placementId", placement.toString())
                .containsEntry("promotion.listingId", listing.toString())
                .containsEntry("promotion.emailToken", "v1.e.sig").containsEntry("promotion.inAppToken", "v1.i.sig")
                .containsEntry("promotion.ref", "NVP1AAAAA").containsEntry("promotion.slug", "2-bhk-koramangala")
                .containsEntry("promotion.price", "44000").containsEntry("promotion.priceText", "₹44,000/month")
                .containsEntry("promotion.bedrooms", "2").containsEntry("promotion.creativeSlot", "alert_email_1")
                // A signed image URL is not a listing photo we can embed (T-06).
                .doesNotContainKey("promotion.coverImageUrl");
        assertThat(params.values()).noneMatch(v -> v.contains(user.toString()));
    }

    @Test
    void aMalformedPromotedItemIsNoSponsor() {
        var listing = new com.nivas.searchclient.PromotedDtos.PromotedListing(UUID.randomUUID().toString(), null,
                null, "Call 98765 43210", "RENT", BigDecimal.TEN, (short) 1, "A", "B", null, "VILLA");
        var good = new com.nivas.searchclient.PromotedDtos.PromotedItem("ALERT_EMAIL", 1, "alert_email_1",
                UUID.randomUUID().toString(), "v1.e", "v1.i", listing);
        assertThat(AlertSponsor.toSponsor(good)).hasValueSatisfying(
                sponsor -> assertThat(sponsor.title()).isEqualTo("1 BHK Villa for rent in A, B"));
        assertThat(AlertSponsor.toSponsor(
                new com.nivas.searchclient.PromotedDtos.PromotedItem("ALERT_EMAIL", 1, "s", "not-a-uuid", "v1.e",
                        "v1.i", listing))).isEmpty();
        assertThat(AlertSponsor.toSponsor(
                new com.nivas.searchclient.PromotedDtos.PromotedItem("ALERT_EMAIL", 1, "s",
                        UUID.randomUUID().toString(), "", "v1.i", listing))).isEmpty();
        assertThat(AlertSponsor.toSponsor(
                new com.nivas.searchclient.PromotedDtos.PromotedItem("ALERT_EMAIL", 1, "s",
                        UUID.randomUUID().toString(), "v1.e", "v1.i", null))).isEmpty();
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
