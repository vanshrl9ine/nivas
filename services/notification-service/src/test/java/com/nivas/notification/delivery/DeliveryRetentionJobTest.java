package com.nivas.notification.delivery;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Period;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DeliveryRetentionJobTest {

    /** Either would delete the whole delivery log; the bean refuses, so the service does not start. */
    @ParameterizedTest
    @ValueSource(strings = { "P0M", "P-24M", "P1M-40D" })
    void aRetentionThatIsNotPositiveIsRefused(String retention) {
        assertThatThrownBy(() -> new DeliveryRetentionJob(null, Clock.systemUTC(), Period.parse(retention)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nivas.notification.retention must be positive");
    }
}
