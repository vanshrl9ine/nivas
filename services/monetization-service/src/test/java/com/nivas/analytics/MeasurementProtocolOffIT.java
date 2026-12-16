package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.billing.gateway.MockPaymentGateway;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * With {@code NIVAS_GA_MP_ENABLED} at its default (off), a paid order with a
 * consented GA client id queues no purchase and sends nothing (BE2-26). Same
 * context as {@code BillingFlowIT}.
 */
@RequiresDocker
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class })
class MeasurementProtocolOffIT {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockPaymentGateway gateway;

    @Autowired
    MeasurementProtocolSender sender;

    @Test
    void switchedOffNothingIsQueuedOrSent() {
        RestClient http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        ResponseEntity<JsonNode> checkout = http.post().uri("/api/v1/checkout")
                .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.OWNER)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("packageCode", "LISTING_5", "analytics", Map.of("gaClientId", "1234567890.1765000000")))
                .retrieve().toEntity(JsonNode.class);
        assertThat(checkout.getStatusCode().value()).as("%s", checkout.getBody()).isEqualTo(201);
        String orderId = checkout.getBody().path("orderId").asString();
        String body = """
                {"id":"evt_%s","event":"payment.captured","payload":{"payment":{"entity":\
                {"id":"pay_%s","order_id":"%s"}}}}"""
                .formatted(UUID.randomUUID(), UUID.randomUUID().toString().substring(0, 12),
                        checkout.getBody().path("gateway").path("gatewayOrderId").asString());
        ResponseEntity<JsonNode> paid = http.post().uri("/api/v1/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON).header("X-Nivas-Signature", gateway.signForTesting(body))
                .body(body).retrieve().toEntity(JsonNode.class);
        assertThat(paid.getBody().path("fulfilled").asBoolean()).as("%s", paid.getBody()).isTrue();

        // The consented id is kept on the order; with the switch off it goes nowhere.
        assertThat(jdbc.queryForObject("SELECT ga_client_id FROM orders WHERE id = ?::uuid", String.class, orderId))
                .isEqualTo("1234567890.1765000000");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ga_purchases WHERE order_id = ?::uuid", Long.class,
                orderId)).isZero();
        assertThat(sender.sendDue()).isZero();
    }
}
