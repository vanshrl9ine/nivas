package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.nivas.testsupport.TestTokens;
import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;

/**
 * The whole lead path against real Postgres, Kafka and Redis: a listing event
 * fills the replica, a signed-in buyer enquires, and the enquiry leaves through
 * the outbox.
 */
@RequiresDocker
@SpringBootTest(properties = {
        "spring.config.import=classpath:nivas-test.yml",
        // Never reached in this test (the replica answers), but the client needs addresses.
        "nivas.services.listing=http://localhost:1",
        "nivas.client.token-uri=http://localhost:1/oauth2/token" })
@AutoConfigureMockMvc
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
class LeadFlowIT {

    @Autowired
    MockMvc mvc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void listingEventFillsReplicaAndLeadIsPublishedThroughOutbox() throws Exception {
        UUID listingId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID seekerId = UUID.randomUUID();

        // An older version arriving after the newer one must not rewind the replica.
        publish(snapshot(listingId, ownerId, 3, PropertyStatus.ACTIVE, "2BHK in Indiranagar"));
        publish(snapshot(listingId, ownerId, 1, PropertyStatus.DRAFT, "old title"));

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(jdbc.queryForList(
                "SELECT status, version FROM listing_ref WHERE id = ?", listingId))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.get("status")).isEqualTo("ACTIVE");
                    assertThat(((Number) row.get("version")).longValue()).isEqualTo(3L);
                }));
        // Both events consumed (inbox rows), and the stale one ignored.
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM inbox_events WHERE consumer = 'listing-ref'", Long.class) >= 2);
        assertThat(jdbc.queryForObject("SELECT version FROM listing_ref WHERE id = ?", Long.class, listingId))
                .isEqualTo(3L);

        String body = """
                {"name":"Asha","email":"asha@example.test","phone":"+919876543210","message":"Still available?"}""";
        String userToken = TestTokens.bearer(TestTokens.user(seekerId, Role.SEEKER));

        String json = mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .header("Authorization", userToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("NEW"))
                .andReturn().getResponse().getContentAsString();
        String leadId = json.replaceAll(".*\"id\"\\s*:\\s*\"([^\"]+)\".*", "$1");

        // Same seeker, same listing, minutes later: folded into the first lead.
        mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .header("Authorization", userToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(leadId));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, listingId))
                .isEqualTo(1L);

        List<Map<String, Object>> outbox = jdbc.queryForList("""
                SELECT topic, event_type, aggregate_id, payload::text AS payload FROM outbox_events
                WHERE payload -> 'payload' ->> 'leadId' = ?
                   OR payload -> 'payload' -> 'params' ->> 'leadId' = ?
                ORDER BY id""", leadId, leadId);
        assertThat(outbox).hasSize(2);
        assertThat(outbox.get(0))
                .containsEntry("topic", Topics.LEAD)
                .containsEntry("event_type", EventTypes.LEAD_CREATED)
                .containsEntry("aggregate_id", listingId.toString());
        assertThat((String) outbox.get(0).get("payload"))
                .contains(ownerId.toString(), seekerId.toString(), "2BHK in Indiranagar")
                // Contact details stay in lead-service.
                .doesNotContain("asha@example.test", "9876543210");
        assertThat(outbox.get(1))
                .containsEntry("topic", Topics.NOTIFICATION)
                .containsEntry("event_type", EventTypes.NOTIFICATION_REQUESTED);
        assertThat((String) outbox.get(1).get("payload")).contains("lead.new", ownerId.toString(), "IN_APP");

        // The owner sees it in their stats; JPQL projection is exercised for real.
        mvc.perform(get("/api/v1/leads/stats")
                        .header("Authorization", TestTokens.bearer(TestTokens.user(ownerId, Role.OWNER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.newCount").value(1));

        // Someone else may not read the listing's enquiries.
        mvc.perform(get("/api/v1/properties/{id}/leads", listingId).header("Authorization", userToken))
                .andExpect(status().isForbidden());
    }

    /** PM-23: a seeker can list what they have asked about; nobody else's enquiries show up. */
    @Test
    void seekersSeeTheEnquiriesTheySent() throws Exception {
        UUID listingId = UUID.randomUUID();
        UUID seekerId = UUID.randomUUID();
        publish(snapshot(listingId, UUID.randomUUID(), 1, PropertyStatus.ACTIVE, "3BHK in Baner"));
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, listingId) == 1);

        String userToken = TestTokens.bearer(TestTokens.user(seekerId, Role.SEEKER));
        String leadId = mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .header("Authorization", userToken)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Ravi","email":"ravi@example.test","phone":"+919812345678","message":"Visit Sunday?"}"""))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"id\"\\s*:\\s*\"([^\"]+)\".*", "$1");
        // Someone typing the same email without signing in is not this account.
        mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Not Ravi","email":"ravi@example.test","phone":"+919800000001"}"""))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/me/enquiries").header("Authorization", userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(leadId))
                .andExpect(jsonPath("$.content[0].propertyId").value(listingId.toString()))
                .andExpect(jsonPath("$.content[0].propertyTitle").value("3BHK in Baner"))
                .andExpect(jsonPath("$.content[0].createdAt").exists())
                .andExpect(jsonPath("$.content[0].status").doesNotExist());

        mvc.perform(get("/api/v1/me/enquiries")).andExpect(status().isUnauthorized());
    }

    private void publish(ListingSnapshot snapshot) throws Exception {
        EventEnvelope envelope = codec.envelope(EventTypes.LISTING_CHANGED, snapshot.id().toString(),
                snapshot.version(), snapshot);
        kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(envelope)).get();
    }

    private static ListingSnapshot snapshot(UUID id, UUID ownerId, long version, PropertyStatus status,
            String title) {
        Instant now = Instant.now();
        return new ListingSnapshot(id, version, ownerId, status, title, null, null, null, null, null, null, null,
                List.of(), null, null, null, null, null, null, null, null, new BigDecimal("4500000"), null, null,
                null, null, false, null, null, null, "Bengaluru", "Karnataka", null, null, null, null, null, false,
                0, 0, null, 0, null, now, null, now, now);
    }
}
