package com.nivas.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.notification.NotificationChannel;

/** Review B3-W1-8: a code that outlived its lifetime in the retry queue is never sent. */
class DeliveryExpiryTest {

    static final Instant CREATED = Instant.parse("2026-12-16T10:00:00Z");

    static Delivery delivery(Map<String, String> params) {
        return new Delivery(UUID.randomUUID(), "password-reset:x", "auth.password_reset_sms", NotificationChannel.SMS,
                UUID.randomUUID(), null, params, 2, CREATED);
    }

    @Test
    void aCodeExpiresWithItsLifetime() {
        Delivery reset = delivery(Map.of("code", "123456", "expiresInMinutes", "30"));
        assertThat(reset.expired(CREATED.plusSeconds(29 * 60))).isFalse();
        assertThat(reset.expired(CREATED.plusSeconds(31 * 60))).isTrue();
    }

    @Test
    void withoutALifetimeNothingExpires() {
        assertThat(delivery(Map.of("listingTitle", "2 BHK")).expired(CREATED.plusSeconds(86_400))).isFalse();
        assertThat(delivery(Map.of("expiresInMinutes", "soon")).expired(CREATED.plusSeconds(86_400))).isFalse();
        assertThat(delivery(null).expired(CREATED.plusSeconds(86_400))).isFalse();
    }
}
