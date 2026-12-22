package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.contact.ContactReveals;
import com.nivas.contracts.identity.Role;
import com.nivas.lead.crm.FollowUpReminderJob;
import com.nivas.messaging.OutboxRelay;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

/** The privacy policy's 24 months, against real Postgres: what goes, what stays, and what the seller then sees. */
@RequiresDocker
@SpringBootTest(properties = { "spring.config.import=classpath:nivas-test.yml",
        // The relay runs once at start-up only, so a PENDING row in a test stays PENDING.
        "nivas.outbox.poll-interval=3600000" })
@AutoConfigureMockMvc
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
class LeadRetentionIT {

    private static final Instant LIMIT = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(24).toInstant();
    private static final Instant TOO_OLD = LIMIT.minus(Duration.ofHours(1));
    private static final Instant RECENT_ENOUGH = LIMIT.plus(Duration.ofHours(1));

    @Autowired
    LeadRetentionJob job;

    @Autowired
    FollowUpReminderJob reminders;

    @Autowired
    ContactReveals reveals;

    @Autowired
    OutboxRelay outbox;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    MockMvc mvc;

    @Test
    void leadsPast24MonthsGoWithTheirNotesAndTheSellersCrmCarriesOn() throws Exception {
        UUID seller = UUID.randomUUID();
        UUID buyer = UUID.randomUUID();
        UUID listing = listing(seller);
        UUID old = lead(listing, buyer, "Old Buyer", TOO_OLD);
        UUID kept = lead(listing, buyer, "Kept Buyer", RECENT_ENOUGH);
        note(old);
        note(kept);
        // Both have a reminder due; the old lead's must not go out once the lead is gone.
        jdbc.update("UPDATE leads SET follow_up_at = now() - interval '1 minute' WHERE listing_id = ?", listing);

        job.run();
        reminders.run();

        assertThat(jdbc.queryForList("SELECT id FROM leads WHERE listing_id = ?", UUID.class, listing))
                .containsExactly(kept);
        assertThat(jdbc.queryForList("SELECT lead_id FROM lead_notes WHERE lead_id IN (?, ?)", UUID.class, old, kept))
                .containsExactly(kept);
        assertThat(jdbc.queryForList("SELECT aggregate_id FROM outbox_events WHERE aggregate_id IN (?, ?)",
                String.class, old.toString(), kept.toString())).containsExactly(kept.toString());

        String token = TestTokens.bearer(TestTokens.user(seller, Role.OWNER));
        for (String list : new String[] { "/api/v1/leads", "/api/v1/leads/follow-ups",
                "/api/v1/properties/" + listing + "/leads" }) {
            mvc.perform(get(list).header("Authorization", token)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.content[0].id").value(kept.toString()));
        }
        mvc.perform(get("/api/v1/leads/counts").param("propertyIds", listing.toString())
                .header("Authorization", token)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/leads/stats").header("Authorization", token)).andExpect(status().isOk());
        String csv = mvc.perform(get("/api/v1/leads/export.csv").header("Authorization", token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(csv).contains("Kept Buyer").doesNotContain("Old Buyer");
        // A page still showing the old lead gets "not found", not an error.
        mvc.perform(get("/api/v1/leads/{id}/notes", old).header("Authorization", token))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/leads/{id}/notes", old).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"Called\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/me/enquiries").header("Authorization",
                TestTokens.bearer(TestTokens.user(buyer, Role.SEEKER)))).andExpect(status().isOk());
    }

    @Test
    void aRevealGoes24MonthsAfterTheNumberWasLastShown() {
        UUID listing = listing(UUID.randomUUID());
        UUID gone = reveal(listing, UUID.randomUUID(), TOO_OLD, null);
        UUID kept = reveal(listing, UUID.randomUUID(), RECENT_ENOUGH, null);
        // Its lead is a little older than the row: the row stays and only lets go of the lead.
        UUID keptWithoutLead = reveal(listing, UUID.randomUUID(), RECENT_ENOUGH,
                lead(listing, UUID.randomUUID(), "Old Buyer", TOO_OLD));

        job.run();

        assertThat(jdbc.queryForList("SELECT id FROM contact_reveals WHERE listing_id = ?", UUID.class, listing))
                .doesNotContain(gone).containsExactlyInAnyOrder(kept, keptWithoutLead);
        assertThat(jdbc.queryForObject("SELECT lead_id FROM contact_reveals WHERE id = ?", UUID.class,
                keptWithoutLead)).isNull();
    }

    /** One row per buyer and listing: shown again, it must not go on recording when it was shown years ago. */
    @Test
    void aRevealThatCountsAgainForgetsTheEarlierOne() {
        UUID listing = listing(UUID.randomUUID());
        UUID buyer = UUID.randomUUID();
        UUID id = reveal(listing, buyer, TOO_OLD, null);
        Instant now = Instant.now();

        assertThat(reveals.claim(buyer, listing, now, now.minus(Duration.ofDays(30)))).contains(id);
        job.run();

        assertThat(jdbc.queryForObject("SELECT created_at FROM contact_reveals WHERE id = ?", Timestamp.class, id)
                .toInstant()).isAfter(now.minus(Duration.ofDays(1)));
    }

    @Test
    void aBacklogIsClearedByTwoInstancesAtOnceWithoutWaitingForALockedLead() throws Exception {
        UUID listing = listing(UUID.randomUUID());
        UUID locked = lead(listing, null, "Being edited", TOO_OLD.minus(Duration.ofDays(1)));
        jdbc.update("""
                INSERT INTO leads (listing_id, name, phone, dedupe_key, created_at)
                SELECT ?, 'Old Buyer', '9812300000', 'p:' || n, ? FROM generate_series(1, ?) n""",
                listing, Timestamp.from(TOO_OLD), 2 * LeadRetentionJob.BATCH_SIZE + 1);

        transactions.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT id FROM leads WHERE id = ? FOR UPDATE", UUID.class, locked);
            CompletableFuture<Void> one = CompletableFuture.runAsync(job::run);
            CompletableFuture<Void> two = CompletableFuture.runAsync(job::run);
            CompletableFuture.allOf(one, two).orTimeout(30, TimeUnit.SECONDS).join();
        });
        assertThat(jdbc.queryForList("SELECT id FROM leads WHERE listing_id = ?", UUID.class, listing))
                .containsExactly(locked);

        job.run();
        assertThat(jdbc.queryForList("SELECT id FROM leads WHERE listing_id = ?", UUID.class, listing)).isEmpty();
    }

    /** A parked seller alert carries the buyer's name and phone; nothing else ever removes it. */
    @Test
    void parkedOutboxEventsGoAfter24MonthsAndUnpublishedOnesNever() {
        UUID gone = outboxEvent("FAILED", TOO_OLD);
        UUID kept = outboxEvent("FAILED", RECENT_ENOUGH);
        UUID pending = outboxEvent("PENDING", TOO_OLD);

        outbox.purgeFailed();

        assertThat(jdbc.queryForList("SELECT event_id FROM outbox_events WHERE event_id IN (?, ?, ?)", UUID.class,
                gone, kept, pending)).containsExactlyInAnyOrder(kept, pending);
    }

    private UUID listing(UUID owner) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO listing_ref (id, owner_id, title, status, version) VALUES (?, ?, '2BHK', 'ACTIVE', 1)",
                id, owner);
        return id;
    }

    private UUID lead(UUID listing, UUID seeker, String name, Instant createdAt) {
        return jdbc.queryForObject("""
                INSERT INTO leads (listing_id, seeker_id, name, phone, message, dedupe_key, created_at)
                VALUES (?, ?, ?, '9812300000', 'Is it available?', ?, ?) RETURNING id""", UUID.class,
                listing, seeker, name, "p:" + UUID.randomUUID(), Timestamp.from(createdAt));
    }

    /** Written today, so only its lead's age can be what deletes it. */
    private void note(UUID lead) {
        jdbc.update("INSERT INTO lead_notes (lead_id, author_id, body) VALUES (?, ?, 'Wants a Sunday visit')", lead,
                UUID.randomUUID());
    }

    private UUID reveal(UUID listing, UUID buyer, Instant at, UUID lead) {
        return jdbc.queryForObject("""
                INSERT INTO contact_reveals (user_id, listing_id, lead_id, revealed_at, created_at)
                VALUES (?, ?, ?, ?, ?) RETURNING id""", UUID.class, buyer, listing, lead, Timestamp.from(at),
                Timestamp.from(at));
    }

    private UUID outboxEvent(String status, Instant createdAt) {
        UUID eventId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO outbox_events (event_id, topic, event_type, aggregate_id, payload, status, created_at)
                VALUES (?, 'nivas.notification.v1', 'notification.requested', 'lead',
                        '{"params": {"leadName": "Old Buyer"}}', ?, ?)""", eventId, status, Timestamp.from(createdAt));
        return eventId;
    }
}
