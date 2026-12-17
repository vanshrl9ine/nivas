package com.nivas.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.contracts.events.PromotionEvent;
import com.nivas.notification.NotificationChannel;

/** BE3-11: which sent deliveries count an EMAIL impression of the alert sponsor. */
class EmailImpressionTest {

    private final UUID placement = UUID.randomUUID();
    private final UUID listing = UUID.randomUUID();
    private final Map<String, String> sponsored = Map.of("promotion.surface", "ALERT_EMAIL",
            "promotion.placementId", placement.toString(), "promotion.listingId", listing.toString(),
            "promotion.emailToken", "v1.e.sig", "promotion.inAppToken", "v1.i.sig");

    @Test
    void aSponsoredAlertEmailCountsOneImpressionKeyedByTheDelivery() {
        Delivery email = delivery(NotificationChannel.EMAIL, sponsored);

        PromotionEvent event = DeliveryDispatcher.emailImpression(email).orElseThrow();

        assertThat(event.placementId()).isEqualTo(placement);
        assertThat(event.listingId()).isEqualTo(listing);
        assertThat(event.surface()).isEqualTo("ALERT_EMAIL");
        assertThat(event.scopeKey()).isEmpty();
        assertThat(event.type()).isEqualTo(PromotionEvent.Type.IMPRESSION);
        assertThat(event.channel()).isEqualTo(PromotionEvent.Channel.EMAIL);
        assertThat(event.dedupeKey()).isEqualTo(email.id().toString());
        assertThat(event.eventId()).isNotNull();
        assertThat(event.occurredAt()).isNotNull();
    }

    @Test
    void theInAppCopyAnUnsponsoredAlertAndAMalformedSponsorCountNothing() {
        assertThat(DeliveryDispatcher.emailImpression(delivery(NotificationChannel.IN_APP, sponsored))).isEmpty();
        assertThat(DeliveryDispatcher.emailImpression(delivery(NotificationChannel.EMAIL,
                Map.of("matchCount", "1")))).isEmpty();
        assertThat(DeliveryDispatcher.emailImpression(delivery(NotificationChannel.EMAIL, null))).isEmpty();
        assertThat(DeliveryDispatcher.emailImpression(delivery(NotificationChannel.EMAIL,
                Map.of("promotion.placementId", "not-a-uuid", "promotion.listingId", listing.toString()))))
                .isEmpty();
    }

    private static Delivery delivery(NotificationChannel channel, Map<String, String> params) {
        return new Delivery(UUID.randomUUID(), "saved-search:x", "saved_search.alert", channel, UUID.randomUUID(),
                null, params, 1);
    }
}
