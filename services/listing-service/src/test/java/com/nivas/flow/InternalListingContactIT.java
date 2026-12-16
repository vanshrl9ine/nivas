package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Review B1-W2-2: lead-service's reveal reads {@code GET /internal/listings/{id}/contact}
 * (§3.13). It answers service tokens only, with exactly the §3.13 fields.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class InternalListingContactIT {

    @LocalServerPort
    int port;

    RestClient http;
    UUID owner;
    String ownerToken;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        owner = UUID.randomUUID();
        ownerToken = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
    }

    @Test
    void revealReadsTheAddressWithAServiceToken() {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(Map.ofEntries(
                        Map.entry("title", "Bright 2 BHK near the metro"),
                        Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                        Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                        Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                        Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"),
                        Map.entry("state", "Karnataka"), Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                        Map.entry("addressLine", "Flat 4B, 12th Cross"), Map.entry("pincode", "560034"),
                        Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))))
                .retrieve().body(JsonNode.class);
        UUID id = UUID.fromString(created.get("id").asString());

        String service = TestTokens.bearer(TestTokens.service("lead-service"));
        var response = http.get().uri("/internal/listings/{id}/contact", id).header("Authorization", service)
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("ownerId", "status", "contactPreference",
                "addressVisibility", "addressLine", "pincode");
        assertThat(body.get("ownerId").asString()).isEqualTo(owner.toString());
        assertThat(body.get("status").asString()).isEqualTo("DRAFT");
        assertThat(body.get("contactPreference").asString()).isEqualTo("PHONE_AND_ENQUIRY");
        assertThat(body.get("addressVisibility").asString()).isEqualTo("PRIVATE");
        assertThat(body.get("addressLine").asString()).isEqualTo("Flat 4B, 12th Cross");
        assertThat(body.get("pincode").asString()).isEqualTo("560034");

        assertThat(http.get().uri("/internal/listings/{id}/contact", id).header("Authorization", ownerToken)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.get().uri("/internal/listings/{id}/contact", id).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.get().uri("/internal/listings/{id}/contact", UUID.randomUUID())
                .header("Authorization", service).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
