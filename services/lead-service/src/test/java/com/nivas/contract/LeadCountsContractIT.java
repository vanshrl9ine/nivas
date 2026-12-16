package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for lead counts and repeat enquiries (backlog §3.6, BE3-05; QA1-G, written red first). UAT-138,
 * UAT-054.
 *
 * <p>{@code GET /api/v1/leads/counts?propertyIds=} answers {@code {"<id>":{"total","new"}}} for the caller's own
 * listings only (others omitted), at most 50 ids, {@code private, no-store}. A repeat enquiry inside the dedupe
 * window is {@code 200 {"id","deduplicated":true}}: the message is kept as a note and the lead is NEW again. The
 * enquiry rate limit is spent only on a new lead, after the listing-exists check. Same application context as
 * {@code ContactRevealContractIT} (same annotations and listing stand-in, which answers 404 for an unknown listing
 * as listing-service does), so no extra containers.
 */
@RequiresDocker
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.config.import=classpath:nivas-test.yml")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ExtendWith(ContactRevealContractIT.Pending.class)
@ContextConfiguration(initializers = ContactRevealContractIT.StandIns.class)
class LeadCountsContractIT {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Duration REPLICA = Duration.ofSeconds(60);

    @LocalServerPort
    int port;

    RestClient http;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    /** UAT-138: counts match the per-listing lists; NEW is counted apart; another seller's listing is omitted. */
    @Test
    void countsMatchTheListsAndOmitOtherSellersListings() {
        UUID seller = UUID.randomUUID();
        UUID busy = listing(seller);
        UUID quiet = listing(seller);
        UUID foreign = listing(UUID.randomUUID());
        List<String> leads = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            leads.add(enquire(busy, UUID.randomUUID(), "Is it still available? (" + i + ")").get("id").asString());
        }
        enquire(foreign, UUID.randomUUID(), "Hello");
        assertThat(markContacted(leads.get(0), seller).getStatusCode().value()).isEqualTo(200);

        ResponseEntity<String> r = counts(seller, busy + "," + quiet + "," + foreign);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        assertThat(r.getHeaders().getCacheControl()).contains("private").contains("no-store");
        JsonNode counts = JSON.readTree(r.getBody());
        assertThat(counts.path(busy.toString()).path("total").asInt()).isEqualTo(3);
        assertThat(counts.path(busy.toString()).path("new").asInt()).isEqualTo(2);
        assertThat(counts.has(foreign.toString())).as("another seller's listing").isFalse();
        if (counts.has(quiet.toString())) {
            assertThat(counts.path(quiet.toString()).path("total").asInt()).isZero();
        }
        assertThat(counts.path(busy.toString()).path("total").asLong()).isEqualTo(listTotal(busy, seller));
    }

    /** §3.6: more than 50 ids is 400; anonymous is 401. */
    @Test
    void moreThanFiftyIdsIs400() {
        UUID seller = UUID.randomUUID();
        String fifty = IntStream.range(0, 50).mapToObj(i -> UUID.randomUUID().toString())
                .collect(Collectors.joining(","));
        assertThat(counts(seller, fifty).getStatusCode().value()).isEqualTo(200);
        assertThat(counts(seller, fifty + "," + UUID.randomUUID()).getStatusCode().value()).isEqualTo(400);
        assertThat(http.get().uri("/api/v1/leads/counts?propertyIds=" + fifty).retrieve().toEntity(String.class)
                .getStatusCode().value()).isEqualTo(401);
    }

    /** UAT-054: the same person asking again is not dropped: 200 deduplicated, kept as a note, NEW again. */
    @Test
    void aRepeatEnquiryIsKeptAndTheLeadIsNewAgain() {
        UUID seller = UUID.randomUUID();
        UUID home = listing(seller);
        UUID seeker = UUID.randomUUID();
        ResponseEntity<String> first = post(home, seeker, "First question: is parking included?", null);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        String leadId = JSON.readTree(first.getBody()).get("id").asString();
        markContacted(leadId, seller);

        ResponseEntity<String> again = post(home, seeker, "Second question: can I visit on Sunday?", null);
        assertThat(again.getStatusCode().value()).as(again.getBody()).isEqualTo(200);
        JsonNode body = JSON.readTree(again.getBody());
        assertThat(body.get("id").asString()).isEqualTo(leadId);
        assertThat(body.path("deduplicated").asBoolean()).isTrue();

        JsonNode lead = JSON.readTree(get("/api/v1/properties/" + home + "/leads", seller).getBody())
                .get("content").get(0);
        assertThat(lead.get("status").asString()).isEqualTo("NEW");
        String seen = lead + get("/api/v1/leads/" + leadId + "/notes", seller).getBody();
        assertThat(seen).contains("parking").contains("Sunday");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, home))
                .isEqualTo(1);
    }

    /** BE3-05: one Idempotency-Key is one enquiry, and its replays do not use up the caller's budget. */
    @Test
    void replaysOfOneKeyDoNotUseTheBudget() {
        UUID home = listing(UUID.randomUUID());
        UUID seeker = UUID.randomUUID();
        String key = UUID.randomUUID().toString();
        for (int i = 0; i < 8; i++) {
            ResponseEntity<String> r = post(home, seeker, "Is it pet friendly?", key);
            assertThat(r.getStatusCode().value()).as("attempt %d: %s", i + 1, r.getBody()).isIn(200, 201);
        }
        // The budget is still there for a genuinely new enquiry.
        assertThat(post(listing(UUID.randomUUID()), seeker, "And this one?", null).getStatusCode().value())
                .isEqualTo(201);
    }

    /** BE3-05: asking about a listing that does not exist is 404 every time, and costs no budget. */
    @Test
    void unknownListingsAre404AndCostNothing() {
        UUID seeker = UUID.randomUUID();
        for (int i = 0; i < 6; i++) {
            assertThat(post(UUID.randomUUID(), seeker, "Hello?", null).getStatusCode().value())
                    .as("attempt %d", i + 1).isEqualTo(404);
        }
        assertThat(post(listing(UUID.randomUUID()), seeker, "Real question", null).getStatusCode().value())
                .isEqualTo(201);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> get(String path, UUID user) {
        return http.get().uri(path).header("Authorization", bearer(user, Role.OWNER)).retrieve()
                .toEntity(String.class);
    }

    private ResponseEntity<String> counts(UUID seller, String ids) {
        return get("/api/v1/leads/counts?propertyIds=" + ids, seller);
    }

    private ResponseEntity<String> markContacted(String leadId, UUID seller) {
        return http.patch().uri("/api/v1/leads/{id}", leadId).header("Authorization", bearer(seller, Role.OWNER))
                .contentType(MediaType.APPLICATION_JSON).body("{\"status\":\"CONTACTED\"}").retrieve()
                .toEntity(String.class);
    }

    private long listTotal(UUID listing, UUID seller) {
        return JSON.readTree(get("/api/v1/properties/" + listing + "/leads", seller).getBody()).get("totalElements")
                .asLong();
    }

    private JsonNode enquire(UUID listing, UUID seeker, String message) {
        ResponseEntity<String> r = post(listing, seeker, message, null);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(201);
        return JSON.readTree(r.getBody());
    }

    /** A signed-in seeker's enquiry; the rate limit is per user, so each test's seekers have their own budget. */
    private ResponseEntity<String> post(UUID listing, UUID seeker, String message, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "Arjun Rao");
        body.put("email", "arjun." + seeker.toString().substring(0, 8) + "@example.test");
        body.put("phone", "+919811122233");
        body.put("message", message);
        var request = http.post().uri("/api/v1/properties/{id}/leads", listing)
                .header("Authorization", bearer(seeker, Role.SEEKER)).contentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            request = request.header("Idempotency-Key", idempotencyKey);
        }
        return request.body(body).retrieve().toEntity(String.class);
    }

    static String bearer(UUID user, Role role) {
        return TestTokens.bearer(TestTokens.user(user, role));
    }

    /** An ACTIVE listing in lead-service's replica, delivered as listing-service publishes it. */
    private UUID listing(UUID owner) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("id", id);
        s.put("version", 1);
        s.put("ownerId", owner);
        s.put("status", "ACTIVE");
        s.put("title", "Bright 2 BHK near the metro");
        s.put("listingType", "RENT");
        s.put("propertyType", "APARTMENT");
        s.put("price", 40000);
        s.put("city", "Bengaluru");
        s.put("state", "Karnataka");
        s.put("sellerType", "OWNER");
        s.put("publishedAt", now);
        s.put("createdAt", now);
        s.put("updatedAt", now);
        kafka.send(Topics.LISTING, id.toString(),
                codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), 1, s))).join();
        await().atMost(REPLICA).until(() -> jdbc.queryForObject("SELECT count(*) FROM listing_ref WHERE id = ?",
                Long.class, id) == 1);
        return id;
    }
}
