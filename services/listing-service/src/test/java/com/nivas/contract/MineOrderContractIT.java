package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Launch contract for the seller's own listing list, {@code GET /api/v1/properties/mine} (backlog §3.3, BE1-10;
 * QA1-G, written red first). UAT-044.
 *
 * <p>Default order {@code updatedAt desc, id desc} so equal timestamps page without gaps or repeats; {@code size}
 * at most 100; {@code sort} only on {@code updatedAt, publishedAt, price, status, id}; items carry {@code ref},
 * {@code slug} and {@code citySlug}. Same application context as {@code SeoContractIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(SeoContractIT.Pending.class)
class MineOrderContractIT {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String MINE = "/api/v1/properties/mine";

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

    /** UAT-044: 25 listings with one updatedAt, paged at 7, come back once each, newest id first. */
    @Test
    void equalTimestampsPageWithoutGapsOrRepeats() {
        List<String> ids = createDrafts(25);
        sameUpdatedAt(ids);

        List<String> seen = new ArrayList<>();
        for (int page = 0; page < 4; page++) {
            JsonNode body = mine("?size=7&page=" + page);
            assertThat(body.get("size").asInt()).isEqualTo(7);
            assertThat(body.get("totalElements").asLong()).isEqualTo(25);
            body.get("content").forEach(item -> seen.add(item.get("id").asString()));
        }
        assertThat(seen).hasSize(25).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(ids);
        // Postgres orders uuids bytewise, which is the order of their lower-case text.
        assertThat(seen).isEqualTo(ids.stream().sorted(Comparator.reverseOrder()).toList());
    }

    /**
     * §3.3: the default order is updatedAt desc. The expected order (second, first, third draft) is neither the
     * creation order, its reverse, nor the order the rows were last written in, so an unsorted query cannot pass
     * by chance (it did while the line waited on BE1-10).
     */
    @Test
    void newestChangeComesFirstByDefault() {
        List<String> ids = createDrafts(3);
        Instant base = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        long[] minutesAgo = { 1, 0, 2 };
        for (int i = 0; i < ids.size(); i++) {
            jdbc.update("UPDATE properties SET updated_at = ? WHERE id = ?::uuid",
                    Timestamp.from(base.minusSeconds(60L * minutesAgo[i])), ids.get(i));
        }
        List<String> order = new ArrayList<>();
        mine("").get("content").forEach(item -> order.add(item.get("id").asString()));
        assertThat(order).isEqualTo(List.of(ids.get(1), ids.get(0), ids.get(2)));
    }

    /** §3.3: at most 100 per page; above is 400, not silently capped. */
    @Test
    void pageSizeAbove100Is400() {
        createDrafts(1);
        assertThat(get(MINE + "?size=100").getStatusCode().value()).isEqualTo(200);
        assertBadRequest(get(MINE + "?size=101"));
        assertBadRequest(get(MINE + "?size=1000"));
    }

    /** §3.3: sorting only on the whitelisted fields; anything else (an internal column) is 400. */
    @Test
    void sortIsWhitelisted() {
        createDrafts(1);
        for (String field : List.of("updatedAt", "publishedAt", "price", "status", "id")) {
            assertThat(get(MINE + "?sort=" + field + ",asc").getStatusCode().value()).as(field).isEqualTo(200);
        }
        assertBadRequest(get(MINE + "?sort=ownerId"));
        assertBadRequest(get(MINE + "?sort=description,desc"));
    }

    /** UAT-044: several sort keys work; equal timestamps then follow the second key. */
    @Test
    void severalSortKeysWork() {
        List<String> ids = createDrafts(5);
        sameUpdatedAt(ids);
        List<String> order = new ArrayList<>();
        mine("?sort=updatedAt,desc&sort=id,asc").get("content")
                .forEach(item -> order.add(item.get("id").asString()));
        assertThat(order).isEqualTo(ids.stream().sorted().toList());
    }

    /** §3.3: each item carries the ref, the computed slug and the city slug. */
    @Test
    void itemsCarryRefSlugAndCitySlug() {
        createDrafts(1);
        JsonNode item = mine("").get("content").get(0);
        assertThat(item.get("ref").asString()).matches("^[0-9abcdefghjkmnpqrstvwxyz]{8}$");
        assertThat(item.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-bengaluru");
        assertThat(item.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(item.has("ownerId")).isFalse();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private JsonNode mine(String query) {
        ResponseEntity<String> r = get(MINE + query);
        assertThat(r.getStatusCode().value()).as("%s: %s", query, r.getBody()).isEqualTo(200);
        return JSON.readTree(r.getBody());
    }

    private ResponseEntity<String> get(String path) {
        return http.get().uri(path).header("Authorization", token).retrieve().toEntity(String.class);
    }

    static void assertBadRequest(ResponseEntity<String> r) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(400);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
    }

    private List<String> createDrafts(int n) {
        Set<String> ids = new LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
            Map<String, Object> body = new HashMap<>(SeoContractIT.listingBody());
            body.put("price", 40000 + i * 100);
            ResponseEntity<String> r = http.post().uri("/api/v1/properties").header("Authorization", token)
                    .body(body).retrieve().toEntity(String.class);
            assertThat(r.getStatusCode().value()).as("create: %s", r.getBody()).isEqualTo(201);
            ids.add(JSON.readTree(r.getBody()).get("id").asString());
        }
        return new ArrayList<>(ids);
    }

    private void sameUpdatedAt(List<String> ids) {
        Timestamp at = Timestamp.from(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        for (String id : ids) {
            jdbc.update("UPDATE properties SET updated_at = ? WHERE id = ?::uuid", at, id);
        }
    }
}
