package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** BE1-20: off by default, nothing kept without GA's client id, the secret never shown. */
class MeasurementProtocolSenderTest {

    private static final String SECRET = "unit-secret-9d2e";

    private static GaMeasurementProperties settings(boolean enabled, String secret, int maxAttempts) {
        return new GaMeasurementProperties(enabled, "G-UNIT", secret, "http://localhost:9", Duration.ofSeconds(10),
                maxAttempts);
    }

    @Test
    void switchedOffItKeepsAndSendsNothing() {
        JdbcClient jdbc = mock(JdbcClient.class);
        var sender = new MeasurementProtocolSender(settings(false, SECRET, 3), jdbc,
                mock(PlatformTransactionManager.class));
        sender.remember(UUID.randomUUID(), "123.456");
        assertThat(sender.sendDue()).isZero();
        verifyNoInteractions(jdbc);
    }

    @Test
    void onWithoutASecretItKeepsNothing() {
        JdbcClient jdbc = mock(JdbcClient.class);
        var sender = new MeasurementProtocolSender(settings(true, "", 3), jdbc,
                mock(PlatformTransactionManager.class));
        sender.remember(UUID.randomUUID(), "123.456");
        assertThat(sender.sendDue()).isZero();
        verifyNoInteractions(jdbc);
    }

    @Test
    void onlyAnIdOfGasShapeIsKept() {
        JdbcClient jdbc = mock(JdbcClient.class);
        var sender = new MeasurementProtocolSender(settings(true, SECRET, 3), jdbc,
                mock(PlatformTransactionManager.class));
        sender.remember(UUID.randomUUID(), null);
        sender.remember(UUID.randomUUID(), "someone@example.com");
        sender.remember(UUID.randomUUID(), "+919800000000");
        verifyNoInteractions(jdbc);
        assertThat(MeasurementProtocolSender.acceptableClientId(" 1234567890.1765000000 "))
                .isEqualTo("1234567890.1765000000");
        assertThat(MeasurementProtocolSender.acceptableClientId("GA1.1.123.456")).isNull();
    }

    @Test
    void neverMoreThanThreeAttemptsAndTheSecretIsNotPrinted() {
        assertThat(settings(true, SECRET, 10).maxAttempts()).isEqualTo(3);
        assertThat(settings(true, SECRET, 0).maxAttempts()).isEqualTo(1);
        assertThat(settings(true, SECRET, 3).toString()).doesNotContain(SECRET).contains("apiSecret=<set>");

        var sender = new MeasurementProtocolSender(settings(true, SECRET, 3), mock(JdbcClient.class),
                mock(PlatformTransactionManager.class));
        String scrubbed = sender.scrub(new IllegalStateException(
                "I/O error on POST request for \"http://ga/mp/collect?measurement_id=G-UNIT&api_secret=" + SECRET
                        + "\": timed out"));
        assertThat(scrubbed).doesNotContain(SECRET).contains("api_secret=***");
    }

    @Test
    void theEventCarriesTheListingAndItsKindOnly() {
        UUID listing = UUID.randomUUID();
        var body = MeasurementProtocolSender.listingPublished("1.2", listing, "SALE", "VILLA");
        assertThat(body).containsOnlyKeys("client_id", "events");
        assertThat(body.toString()).contains("listing_published").contains(listing.toString()).contains("SALE")
                .contains("VILLA");
    }
}
