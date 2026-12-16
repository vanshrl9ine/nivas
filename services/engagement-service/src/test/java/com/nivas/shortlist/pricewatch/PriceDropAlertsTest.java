package com.nivas.shortlist.pricewatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.listingref.TestListings;

/** BE3-19 (F-39): what counts as a price drop, and what the alert says. */
class PriceDropAlertsTest {

    @Test
    void aDropOfOnePercentOrMoreCounts() {
        assertThat(PriceDropAlerts.isDrop(bd(40_000), bd(39_200))).as("2 %").isTrue();
        assertThat(PriceDropAlerts.isDrop(bd(40_000), bd(39_600))).as("exactly 1 %").isTrue();
        assertThat(PriceDropAlerts.isDrop(bd(40_000), bd(39_800))).as("0.5 %").isFalse();
        assertThat(PriceDropAlerts.isDrop(bd(40_000), bd(41_000))).as("a rise").isFalse();
        assertThat(PriceDropAlerts.isDrop(bd(40_000), bd(40_000))).isFalse();
        assertThat(PriceDropAlerts.isDrop(null, bd(39_000))).as("first snapshot").isFalse();
        assertThat(PriceDropAlerts.isDrop(bd(40_000), null)).isFalse();
    }

    @Test
    void theAlertNamesTheHomeByItsFieldsNeverTheSellersTitle() {
        UUID id = UUID.randomUUID();
        var listing = TestListings.ref(TestListings.with(TestListings.listing(id), "title",
                "Call 98765 43210 for a deal", "ref", "NVPD00001", "price", 39_200));

        Map<String, String> params = PriceDropAlerts.params(listing, bd(40_000), bd(39_200));

        assertThat(params).containsEntry("listingTitle", "2 BHK Apartment for rent")
                .containsEntry("city", "Koramangala, Bengaluru").containsEntry("price", "₹39,200/month")
                .containsEntry("oldPrice", "₹40,000/month").containsEntry("dropPercent", "2")
                .containsEntry("ref", "NVPD00001").containsEntry("url", "/properties/NVPD00001");
        assertThat(String.join(" ", params.values())).doesNotContain("98765").doesNotContain("deal");
    }

    private static BigDecimal bd(long value) {
        return BigDecimal.valueOf(value);
    }
}
