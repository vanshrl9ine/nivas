package com.nivas.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class NotificationBasicsTest {

    @Test
    void backoffDoublesAndIsCapped() {
        NotificationProperties properties = new NotificationProperties(false, 5, Duration.ofSeconds(30),
                Duration.ofMinutes(3), Duration.ofSeconds(15), 50);
        assertThat(properties.backoffAfter(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(properties.backoffAfter(2)).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.backoffAfter(3)).isEqualTo(Duration.ofMinutes(2));
        assertThat(properties.backoffAfter(4)).isEqualTo(Duration.ofMinutes(3));
        assertThat(properties.backoffAfter(40)).isEqualTo(Duration.ofMinutes(3));
    }

    @Test
    void channelIsTheProducersChoiceOrInferred() {
        UUID user = UUID.randomUUID();
        assertThat(NotificationChannel.resolve("sms", null, user)).isEqualTo(NotificationChannel.SMS);
        assertThat(NotificationChannel.resolve(null, "a@b.test", null)).isEqualTo(NotificationChannel.EMAIL);
        assertThat(NotificationChannel.resolve(null, "+919876543210", null)).isEqualTo(NotificationChannel.SMS);
        assertThat(NotificationChannel.resolve("CARRIER_PIGEON", null, user)).isEqualTo(NotificationChannel.IN_APP);
        assertThat(NotificationChannel.resolve(null, null, null)).isNull();
    }
}
