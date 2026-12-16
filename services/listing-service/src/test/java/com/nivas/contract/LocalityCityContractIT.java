package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A listing's locality must be in the listing's city (review B1-W1-3, written red first).
 *
 * <p>A Bengaluru listing saved with a Mumbai {@code localityId} gives a Bengaluru card a Mumbai locality link,
 * wrong facet counts and a LOCALITY booking that no city page serves. Create and update both answer 400
 * {@code locality_city_mismatch}, and nothing is stored. Same application context as {@code SeoContractIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(SeoContractIT.Pending.class)
class LocalityCityContractIT {

    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    RestClient http;
    UUID owner;
    String token;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        owner = UUID.randomUUID();
        token = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
    }

    /** A locality of the same city is accepted, so the refusal below is about the city and nothing else. */
    @Test
    void aLocalityOfTheListingsCityIsAccepted() {
        ResponseEntity<String> r = create(locality("bengaluru-koramangala"));
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(201);
    }

    /** B1-W1-3: create with a locality from another city is 400 locality_city_mismatch and stores nothing. */
    @Test
    void createWithALocalityFromAnotherCityIs400() {
        ResponseEntity<String> r = create(locality("mumbai-bandra-west"));
        assertMismatch(r);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM properties WHERE owner_id = ?", Long.class, owner))
                .isZero();
    }

    /** B1-W1-3: the same on update; the stored locality stays the Bengaluru one. */
    @Test
    void updateWithALocalityFromAnotherCityIs400() {
        UUID koramangala = locality("bengaluru-koramangala");
        ResponseEntity<String> created = create(koramangala);
        assertThat(created.getStatusCode().value()).as(created.getBody()).isEqualTo(201);
        String id = JSON.readTree(created.getBody()).get("id").asString();

        Map<String, Object> body = new HashMap<>(SeoContractIT.listingBody());
        body.put("localityId", locality("mumbai-bandra-west").toString());
        ResponseEntity<String> r = http.put().uri("/api/v1/properties/" + id).header("Authorization", token)
                .body(body).retrieve().toEntity(String.class);
        assertMismatch(r);
        assertThat(jdbc.queryForObject("SELECT locality_id FROM properties WHERE id = ?::uuid", UUID.class, id))
                .isEqualTo(koramangala);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> create(UUID localityId) {
        Map<String, Object> body = new HashMap<>(SeoContractIT.listingBody());
        body.put("localityId", localityId.toString());
        return http.post().uri("/api/v1/properties").header("Authorization", token).body(body).retrieve()
                .toEntity(String.class);
    }

    private UUID locality(String slug) {
        return jdbc.queryForObject("SELECT id FROM localities WHERE slug = ?", UUID.class, slug);
    }

    private static void assertMismatch(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(400);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
        JsonNode problem = JSON.readTree(r.getBody());
        String codes = problem.path("code").asString("") + " " + problem.path("errors").toString();
        assertThat(codes).as(r.getBody()).contains("locality_city_mismatch");
    }
}
