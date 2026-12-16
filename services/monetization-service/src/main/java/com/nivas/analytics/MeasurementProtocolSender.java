package com.nivas.analytics;

import java.math.BigDecimal;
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

import com.nivas.billing.domain.PaymentOrder;
import com.nivas.config.GaMeasurementProperties;

import tools.jackson.databind.ObjectMapper;

/**
 * The server-side GA4 {@code purchase} (BE2-26, F-36, UAT-235).
 *
 * <p>When an order is paid, {@link #queuePurchase} writes its event to
 * {@code ga_purchases} in the payment's own transaction, if the Measurement
 * Protocol is on and the buyer's browser sent a consented GA client id at
 * checkout. A payment that rolls back queues nothing; a replayed webhook
 * never reaches here a second time, and the row's key would refuse it anyway.
 * {@link #sendDue} then posts each queued event once and stamps it sent;
 * a failed post is retried on the next poll, up to {@code maxAttempts}.
 *
 * <p>The event carries the order id as {@code transaction_id}, the amount
 * paid, the currency, an optional coupon and the package as the one item:
 * nothing about the buyer but GA's own client id. The API secret travels only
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
    private final ObjectMapper json;
    private final RestClient http;

    public MeasurementProtocolSender(GaMeasurementProperties settings, JdbcClient jdbc,
            PlatformTransactionManager transactionManager, ObjectMapper json) {
        this.settings = settings;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json;
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        requests.setReadTimeout(Duration.ofSeconds(3));
        this.http = RestClient.builder().baseUrl(settings.baseUrl()).requestFactory(requests)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        if (settings.enabled() && !settings.usable()) {
            log.warn("NIVAS_GA_MP_ENABLED is on without NIVAS_GA_MEASUREMENT_ID or NIVAS_GA_API_SECRET: "
                    + "no purchase events will be sent");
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

    /** Queues the order's purchase event, in the payment's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void queuePurchase(PaymentOrder order) {
        if (!settings.usable() || order.getGaClientId() == null) {
            return;
        }
        jdbc.sql("""
                INSERT INTO ga_purchases (order_id, client_id, payload) VALUES (:order, :client, :payload)
                ON CONFLICT (order_id) DO NOTHING
                """)
                .param("order", order.getId())
                .param("client", order.getGaClientId())
                .param("payload", json.writeValueAsString(purchase(order)))
                .update();
    }

    /** The request body: one {@code purchase} event. */
    static Map<String, Object> purchase(PaymentOrder order) {
        BigDecimal value = BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("item_id", order.getSalesPackage().getCode());
        item.put("item_name", order.getSalesPackage().getName());
        item.put("item_category", order.getSalesPackage().getPackageType().name());
        item.put("price", value);
        item.put("quantity", 1);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("transaction_id", order.getId().toString());
        params.put("value", value);
        params.put("currency", order.getCurrency());
        if (order.getCouponCode() != null) {
            params.put("coupon", order.getCouponCode());
        }
        params.put("items", List.of(item));
        return Map.of("client_id", order.getGaClientId(),
                "events", List.of(Map.of("name", "purchase", "params", params)));
    }

    /** @return how many purchases were sent by this call */
    @Scheduled(fixedDelayString = "${nivas.analytics.ga-mp.poll-interval:PT10S}", initialDelayString = "PT5S")
    public int sendDue() {
        if (!settings.usable()) {
            return 0;
        }
        List<UUID> due = jdbc.sql("""
                SELECT order_id FROM ga_purchases WHERE sent_at IS NULL AND gave_up_at IS NULL
                ORDER BY created_at LIMIT :batch
                """)
                .param("batch", BATCH)
                .query(UUID.class)
                .list();
        int sent = 0;
        for (UUID orderId : due) {
            if (Boolean.TRUE.equals(transactions.execute(status -> sendOne(orderId)))) {
                sent++;
            }
        }
        return sent;
    }

    /** Posts one purchase while holding its row, so two replicas never both send it. */
    private boolean sendOne(UUID orderId) {
        Optional<Queued> queued = jdbc.sql("""
                SELECT payload, attempts FROM ga_purchases
                WHERE order_id = :order AND sent_at IS NULL AND gave_up_at IS NULL
                FOR UPDATE SKIP LOCKED
                """)
                .param("order", orderId)
                .query((rs, n) -> new Queued(rs.getString("payload"), rs.getInt("attempts")))
                .optional();
        if (queued.isEmpty()) {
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
                    .body(queued.get().payload())
                    .retrieve()
                    .toBodilessEntity()
                    .getStatusCode().value();
        } catch (RuntimeException e) {
            status = -1;
            log.warn("GA purchase for order {} not sent: {}", orderId, scrub(e));
        }
        int attempts = queued.get().attempts() + 1;
        if (status >= 200 && status < 300) {
            jdbc.sql("UPDATE ga_purchases SET sent_at = now(), attempts = :attempts WHERE order_id = :order")
                    .param("attempts", attempts).param("order", orderId).update();
            log.info("Sent the GA purchase for order {}", orderId);
            return true;
        }
        boolean giveUp = attempts >= settings.maxAttempts();
        jdbc.sql("""
                UPDATE ga_purchases SET attempts = :attempts,
                    gave_up_at = CASE WHEN :giveUp THEN now() ELSE NULL END
                WHERE order_id = :order
                """)
                .param("attempts", attempts).param("giveUp", giveUp).param("order", orderId).update();
        if (status > 0) {
            log.warn("GA purchase for order {} refused with HTTP {}{}", orderId, status,
                    giveUp ? "; giving up" : "; will retry");
        } else if (giveUp) {
            log.warn("GA purchase for order {}: giving up after {} attempts", orderId, attempts);
        }
        return false;
    }

    /** The exception's type and message, with the secret (and the measurement id's query) cut out. */
    String scrub(RuntimeException e) {
        String message = String.valueOf(e.getMessage());
        if (!settings.apiSecret().isEmpty()) {
            message = message.replace(settings.apiSecret(), "***");
        }
        return e.getClass().getSimpleName() + ": " + message.replaceAll("api_secret=[^&\\s\"]*", "api_secret=***");
    }

    private record Queued(String payload, int attempts) {
    }
}
