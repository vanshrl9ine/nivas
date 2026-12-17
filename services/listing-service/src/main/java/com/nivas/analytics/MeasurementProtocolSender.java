package com.nivas.analytics;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * The server-side GA4 {@code listing_published} (BE1-20, F-36, UAT-235).
 *
 * <p>When a listing is created with a consented GA client id and the
 * Measurement Protocol is on, {@link #remember} keeps that id in
 * {@code ga_listing_published}, in the create's own transaction. Nothing is
 * sent then: {@link #sendDue} posts one event once the listing is first
 * published ({@code properties.published_at} set, whether straight away or
 * after review) and stamps it sent. A failed post is retried on the next poll,
 * at most three attempts in all.
 *
 * <p>The event carries the listing id, its listing type and its property type:
 * nothing about the seller but GA's own client id. The API secret travels only
 * in the request URL and is never logged; error messages are scrubbed of it.
 */
@Component
public class MeasurementProtocolSender {

    private static final Logger log = LoggerFactory.getLogger(MeasurementProtocolSender.class);

    /** GA's client id, as the gtag cookie holds it: two numbers joined by a dot. */
    private static final Pattern CLIENT_ID = Pattern.compile("[0-9]{1,20}\\.[0-9]{1,20}");
    private static final int BATCH = 50;

    private final GaMeasurementProperties settings;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final RestClient http;

    public MeasurementProtocolSender(GaMeasurementProperties settings, JdbcClient jdbc,
            PlatformTransactionManager transactionManager) {
        this.settings = settings;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        requests.setReadTimeout(Duration.ofSeconds(3));
        this.http = RestClient.builder().baseUrl(settings.baseUrl()).requestFactory(requests)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        if (settings.enabled() && !settings.usable()) {
            log.warn("NIVAS_GA_MP_ENABLED is on without NIVAS_GA_MEASUREMENT_ID or NIVAS_GA_API_SECRET: "
                    + "no listing_published events will be sent");
        }
    }

    /** The client id if it has GA's shape; anything else is dropped rather than refused. */
    public static String acceptableClientId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return CLIENT_ID.matcher(trimmed).matches() ? trimmed : null;
    }

    /**
     * Keeps a new listing's consented client id for its {@code listing_published},
     * in the create's transaction. Nothing is kept while the sender is off or
     * without an id of GA's shape.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void remember(UUID listingId, String gaClientId) {
        String clientId = acceptableClientId(gaClientId);
        if (!settings.usable() || clientId == null) {
            return;
        }
        jdbc.sql("""
                INSERT INTO ga_listing_published (listing_id, client_id) VALUES (:listing, :client)
                ON CONFLICT (listing_id) DO NOTHING
                """)
                .param("listing", listingId)
                .param("client", clientId)
                .update();
    }

    /** The request body: one {@code listing_published} event. */
    static Map<String, Object> listingPublished(String clientId, UUID listingId, String listingType,
            String propertyType) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("listing_id", listingId.toString());
        params.put("listing_type", listingType);
        params.put("property_type", propertyType);
        return Map.of("client_id", clientId,
                "events", List.of(Map.of("name", "listing_published", "params", params)));
    }

    /** @return how many events were sent by this call */
    @Scheduled(fixedDelayString = "${nivas.analytics.ga-mp.poll-interval:PT10S}", initialDelayString = "PT5S")
    public int sendDue() {
        if (!settings.usable()) {
            return 0;
        }
        List<UUID> due = jdbc.sql("""
                SELECT g.listing_id FROM ga_listing_published g JOIN properties p ON p.id = g.listing_id
                WHERE g.sent_at IS NULL AND g.gave_up_at IS NULL AND p.published_at IS NOT NULL
                ORDER BY g.created_at LIMIT :batch
                """)
                .param("batch", BATCH)
                .query(UUID.class)
                .list();
        int sent = 0;
        for (UUID listingId : due) {
            if (Boolean.TRUE.equals(transactions.execute(status -> sendOne(listingId)))) {
                sent++;
            }
        }
        return sent;
    }

    /** Posts one event while holding its row, so two replicas never both send it. */
    private boolean sendOne(UUID listingId) {
        Optional<Due> due = jdbc.sql("""
                SELECT g.client_id, g.attempts, p.listing_type, p.property_type
                FROM ga_listing_published g JOIN properties p ON p.id = g.listing_id
                WHERE g.listing_id = :listing AND g.sent_at IS NULL AND g.gave_up_at IS NULL
                  AND p.published_at IS NOT NULL
                FOR UPDATE OF g SKIP LOCKED
                """)
                .param("listing", listingId)
                .query((rs, n) -> new Due(rs.getString("client_id"), rs.getInt("attempts"),
                        rs.getString("listing_type"), rs.getString("property_type")))
                .optional();
        if (due.isEmpty()) {
            return false;
        }
        int status;
        try {
            status = http.post()
                    .uri(b -> b.path("/mp/collect")
                            .queryParam("measurement_id", "{id}")
                            .queryParam("api_secret", "{secret}")
                            .build(settings.measurementId(), settings.apiSecret()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(listingPublished(due.get().clientId(), listingId, due.get().listingType(),
                            due.get().propertyType()))
                    .retrieve()
                    .toBodilessEntity()
                    .getStatusCode().value();
        } catch (RuntimeException e) {
            status = -1;
            log.warn("GA listing_published for listing {} not sent: {}", listingId, scrub(e));
        }
        int attempts = due.get().attempts() + 1;
        if (status >= 200 && status < 300) {
            jdbc.sql("UPDATE ga_listing_published SET sent_at = now(), attempts = :attempts WHERE listing_id = :listing")
                    .param("attempts", attempts).param("listing", listingId).update();
            log.info("Sent the GA listing_published for listing {}", listingId);
            return true;
        }
        boolean giveUp = attempts >= settings.maxAttempts();
        jdbc.sql("""
                UPDATE ga_listing_published SET attempts = :attempts,
                    gave_up_at = CASE WHEN :giveUp THEN now() ELSE NULL END
                WHERE listing_id = :listing
                """)
                .param("attempts", attempts).param("giveUp", giveUp).param("listing", listingId).update();
        if (status > 0) {
            log.warn("GA listing_published for listing {} refused with HTTP {}{}", listingId, status,
                    giveUp ? "; giving up" : "; will retry");
        } else if (giveUp) {
            log.warn("GA listing_published for listing {}: giving up after {} attempts", listingId, attempts);
        }
        return false;
    }

    /** The exception's type and message, with the secret (and the api_secret query) cut out. */
    String scrub(RuntimeException e) {
        String message = String.valueOf(e.getMessage());
        if (!settings.apiSecret().isEmpty()) {
            message = message.replace(settings.apiSecret(), "***");
        }
        return e.getClass().getSimpleName() + ": " + message.replaceAll("api_secret=[^&\\s\"]*", "api_secret=***");
    }

    private record Due(String clientId, int attempts, String listingType, String propertyType) {
    }
}
