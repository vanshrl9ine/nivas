package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The weekly seller digest (BE2-28, F-47, UAT-241): a fixture week in March
 * 2025, far from anything the other tests write, triggered by an admin. Same
 * context as {@code AnalyticsFlowIT}.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, AnalyticsFlowIT.TopicsConfig.class })
class WeeklyDigestIT {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate WEEK = LocalDate.of(2025, 3, 3);
    private static final String TRIGGER = "/api/v1/analytics/admin/jobs/weekly-digest/run";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Test
    void oneDigestPerActiveSellerForTheWeekAndNoneForAQuietOne() throws Exception {
        UUID busy = UUID.randomUUID();
        UUID quiet = UUID.randomUUID();
        UUID small = UUID.randomUUID();
        UUID seeker = UUID.randomUUID();

        UUID flat = listing(busy, "Sunny 2BHK in Baner", "NV-1001");
        UUID unseen = UUID.randomUUID();                // leads only, no snapshot yet
        views(flat, busy, WEEK, 3);
        views(flat, busy, WEEK.plusDays(6), 4);          // Sunday: in the week
        views(flat, busy, WEEK.plusDays(7), 5);          // next Monday: not
        lead(flat, busy, at(WEEK.plusDays(2), 10, 0), "ENQUIRY");
        lead(flat, busy, at(WEEK.plusDays(6), 23, 30), "CONTACT_REVEAL"); // 18:00 UTC Sunday: in
        lead(flat, busy, at(WEEK.minusDays(1), 23, 0), "ENQUIRY");        // the Sunday before: not
        lead(unseen, busy, at(WEEK.plusDays(1), 9, 0), null);              // before V5: an enquiry

        UUID old = listing(quiet, "Studio near the station", "NV-1002");
        views(old, quiet, WEEK.minusDays(7), 9);

        UUID shop = listing(small, "Corner shop", "NV-1003");
        views(shop, small, WEEK.plusDays(4), 2);

        mvc.perform(post(TRIGGER).param("weekStart", WEEK.toString())
                        .header("Authorization", TestTokens.bearer(TestTokens.user(busy, Role.OWNER))))
                .andExpect(status().isForbidden());
        mvc.perform(post(TRIGGER).param("weekStart", WEEK.plusDays(1).toString())
                        .header("Authorization", admin()))
                .andExpect(status().isBadRequest());

        JsonNode run = runFor(WEEK);
        assertThat(run.path("job").asString()).isEqualTo("weekly-digest");
        assertThat(run.path("weekStart").asString()).isEqualTo(WEEK.toString());
        assertThat(run.path("requested").asInt()).isEqualTo(2);

        List<JsonNode> mine = digests(busy);
        assertThat(mine).hasSize(1);
        JsonNode command = mine.getFirst();
        assertThat(command.path("template").asString()).isEqualTo("seller.weekly_digest");
        assertThat(command.path("channel").asString()).isEqualTo("EMAIL");
        assertThat(command.path("recipientId").asString()).isEqualTo(busy.toString());
        assertThat(command.path("dedupeKey").asString())
                .isEqualTo("seller.weekly_digest:" + busy + ":" + WEEK);
        JsonNode params = command.path("params");
        assertThat(params.path("weekStart").asString()).isEqualTo("2025-03-03");
        assertThat(params.path("weekEnd").asString()).isEqualTo("2025-03-09");
        assertThat(params.path("views").asString()).isEqualTo("7");
        assertThat(params.path("leads").asString()).isEqualTo("3");
        assertThat(params.path("enquiries").asString()).isEqualTo("2");
        assertThat(params.path("reveals").asString()).isEqualTo("1");
        assertThat(params.path("listingCount").asString()).isEqualTo("2");
        JsonNode listings = JSON.readTree(params.path("listings").asString());
        assertThat(listings).hasSize(2);
        assertThat(listings.get(0).path("title").asString()).isEqualTo("Sunny 2BHK in Baner");
        assertThat(listings.get(0).path("ref").asString()).isEqualTo("NV-1001");
        assertThat(listings.get(0).path("views").asLong()).isEqualTo(7);
        assertThat(listings.get(0).path("enquiries").asLong()).isEqualTo(1);
        assertThat(listings.get(0).path("reveals").asLong()).isEqualTo(1);
        assertThat(listings.get(1).path("title").asString()).isEqualTo("Your listing");
        assertThat(listings.get(1).path("enquiries").asLong()).isEqualTo(1);
        // Nothing about who looked or asked.
        assertThat(command.toString()).doesNotContain(seeker.toString()).doesNotContain("phone")
                .doesNotContain("email");

        assertThat(digests(quiet)).isEmpty();
        assertThat(digests(small)).hasSize(1);
        assertThat(digests(small).getFirst().path("params").path("views").asString()).isEqualTo("2");

        // Run again (a second replica, a second trigger): nothing more.
        assertThat(runFor(WEEK).path("requested").asInt()).isZero();
        assertThat(digests(busy)).hasSize(1);
        assertThat(digests(small)).hasSize(1);
    }

    @Test
    void withoutAWeekTheTriggerRunsTheLastFullOne() throws Exception {
        String body = mvc.perform(post(TRIGGER).header("Authorization", admin()))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        LocalDate week = LocalDate.parse(JSON.readTree(body).path("weekStart").asString());
        assertThat(week.getDayOfWeek()).isEqualTo(DayOfWeek.MONDAY);
        assertThat(week).isBefore(LocalDate.now(IST)).isAfterOrEqualTo(LocalDate.now(IST).minusDays(13));
    }

    @Test
    void aLeadKeepsHowItWasMade() {
        UUID lead = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        LeadEvent event = new LeadEvent(lead, listing, UUID.randomUUID(), UUID.randomUUID(), "NEW", "Flat", "Pune",
                Instant.now(), null, 1, LeadEvent.Source.CONTACT_REVEAL, true, null);
        kafka.send(Topics.LEAD, listing.toString(),
                codec.write(codec.envelope(EventTypes.LEAD_CREATED, listing.toString(), 0, event)));
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc
                .sql("SELECT source FROM lead_facts WHERE lead_id = :id").param("id", lead)
                .query(String.class).optional()).contains("CONTACT_REVEAL"));
    }

    private JsonNode runFor(LocalDate week) throws Exception {
        String body = mvc.perform(post(TRIGGER).param("weekStart", week.toString()).header("Authorization", admin()))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return JSON.readTree(body);
    }

    private List<JsonNode> digests(UUID owner) {
        return jdbc.sql("""
                SELECT payload::text FROM outbox_events WHERE event_type = :type AND aggregate_id = :owner
                """)
                .param("type", EventTypes.NOTIFICATION_REQUESTED)
                .param("owner", owner.toString())
                .query(String.class).list().stream()
                .map(row -> JSON.readTree(row).path("payload"))
                .filter(payload -> payload.path("params").path("weekStart").asString().equals(WEEK.toString()))
                .toList();
    }

    private UUID listing(UUID owner, String title, String ref) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO listing_facts (listing_id, owner_id, status, title, version, ref)
                VALUES (:id, :owner, 'ACTIVE', :title, 1, :ref)
                """)
                .param("id", id).param("owner", owner).param("title", title).param("ref", ref)
                .update();
        return id;
    }

    private void views(UUID listing, UUID owner, LocalDate day, int views) {
        jdbc.sql("INSERT INTO listing_view_daily (listing_id, day, owner_id, views) VALUES (:l, :d, :o, :v)")
                .param("l", listing).param("d", day).param("o", owner).param("v", views)
                .update();
    }

    private void lead(UUID listing, UUID owner, Instant createdAt, String source) {
        jdbc.sql("""
                INSERT INTO lead_facts (lead_id, listing_id, owner_id, status, created_at, last_event_at, source)
                VALUES (:id, :l, :o, 'NEW', :at, :at, :source)
                """)
                .param("id", UUID.randomUUID()).param("l", listing).param("o", owner)
                .param("at", Timestamp.from(createdAt)).param("source", source)
                .update();
    }

    private static Instant at(LocalDate day, int hour, int minute) {
        return LocalDateTime.of(day, java.time.LocalTime.of(hour, minute)).atZone(IST).toInstant();
    }

    private static String admin() {
        return TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
    }
}
