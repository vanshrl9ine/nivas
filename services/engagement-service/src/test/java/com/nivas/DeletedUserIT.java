package com.nivas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.TestListings;
import com.nivas.messaging.EventCodec;
import com.nivas.savedsearch.sponsor.AlertSponsor;
import com.nivas.shortlist.RecentlyViewedService;
import com.nivas.shortlist.ShortlistService;
import com.nivas.shortlist.pricewatch.PriceDropAlerts;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

/** Deleting an account deletes the person's saved data, for good; a deactivation deletes nothing. */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class,
        EngagementFlowIT.TopicsConfig.class })
class DeletedUserIT {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final List<String> SAVED_DATA = List.of("shortlists", "saved_searches", "shortlist_price_alerts",
            "alert_sponsor_exposures");

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private RecentlyViewedService recentlyViewed;

    @Autowired
    private ShortlistService shortlist;

    @Autowired
    private PriceDropAlerts priceDropAlerts;

    @Autowired
    private AlertSponsor sponsors;

    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void deletingAnAccountDeletesItsSavedDataAndDeactivatingDoesNot() throws Exception {
        UUID leaver = UUID.randomUUID();
        UUID deactivated = UUID.randomUUID();
        for (UUID user : List.of(leaver, deactivated)) {
            assertThat(save(user)).isEqualTo(204);
            assertThat(saveSearch(user)).isEqualTo(201);
            jdbc.sql("""
                    INSERT INTO shortlist_price_alerts (user_id, listing_id, listing_version, old_price, new_price)
                    VALUES (:u, :u, 2, 100, 90)""").param("u", user).update();
            jdbc.sql("INSERT INTO alert_sponsor_exposures (user_id, listing_id) VALUES (:u, :u)").param("u", user)
                    .update();
            jdbc.sql("INSERT INTO locality_reviews (locality_id, user_id, rating) VALUES (:u, :u, 4)").param("u", user)
                    .update();
            view(user);
            await().atMost(WAIT).until(() -> recentlyViewed.recentForUser(user, 5).size() == 1);
        }

        // One partition: once the leaver's data is gone, the deactivation has been handled too.
        userChanged(deactivated, false);
        userChanged(leaver, true);
        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(SAVED_DATA).allSatisfy(table -> assertThat(rows(table, leaver)).as(table).isZero());
            assertThat(recentlyViewed.recentForUser(leaver, 5)).isEmpty();
        });
        assertThat(SAVED_DATA).allSatisfy(table -> assertThat(rows(table, deactivated)).as(table).isEqualTo(1));
        assertThat(recentlyViewed.recentForUser(deactivated, 5)).hasSize(1);
        // A review is a public statement about a place: it stays, without the name.
        assertThat(rows("locality_reviews", leaver)).isEqualTo(1);
        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc
                .sql("SELECT first_name FROM reviewer_names WHERE user_id = :u").param("u", leaver)
                .query(String.class).optional()).hasValue("Deleted"));

        // The access token outlives the account, and a view can arrive after the deletion.
        assertThat(save(leaver)).isEqualTo(401);
        assertThat(saveSearch(leaver)).isEqualTo(401);
        view(leaver);
        view(deactivated);
        await().atMost(WAIT).until(() -> recentlyViewed.recentForUser(deactivated, 5).size() == 2);
        assertThat(recentlyViewed.recentForUser(leaver, 5)).isEmpty();

        // A republish sends the deletion again.
        UUID next = UUID.randomUUID();
        assertThat(save(next)).isEqualTo(204);
        userChanged(leaver, true);
        userChanged(next, true);
        await().atMost(WAIT).until(() -> rows("shortlists", next) == 0);
        assertThat(rows("deleted_users", leaver)).isEqualTo(1);
    }

    /** The save has read "not deleted" and not committed yet: the deletion waits for it, and deletes it. */
    @Test
    void aSaveUnderWayWhenTheAccountIsDeletedDoesNotSurvive() throws Exception {
        UUID user = UUID.randomUUID();
        assertDeletedAfterCommit(user, "shortlists", () -> shortlist.save(user, UUID.randomUUID(), null));
    }

    @Test
    void aPriceAlertUnderWayWhenTheAccountIsDeletedDoesNotSurvive() throws Exception {
        UUID user = UUID.randomUUID();
        ListingRef listing = TestListings.ref(TestListings.listing(UUID.randomUUID()));
        jdbc.sql("INSERT INTO shortlists (user_id, property_id) VALUES (:u, :l)").param("u", user)
                .param("l", listing.getId()).update();
        assertDeletedAfterCommit(user, "shortlist_price_alerts",
                () -> assertThat(priceDropAlerts.onPriceChange(listing, dearer(listing))).isEqualTo(1));
    }

    /** An alert that had already chosen its recipients when the account went records nothing for it. */
    @Test
    void anAlertAfterTheDeletionRecordsNothing() {
        UUID user = UUID.randomUUID();
        ListingRef listing = TestListings.ref(TestListings.listing(UUID.randomUUID()));
        jdbc.sql("INSERT INTO shortlists (user_id, property_id) VALUES (:u, :l)").param("u", user)
                .param("l", listing.getId()).update();
        jdbc.sql("INSERT INTO deleted_users (user_id) VALUES (:u)").param("u", user).update();

        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertThat(priceDropAlerts.onPriceChange(listing, dearer(listing))).isZero();
            sponsors.recordExposure(user, new AlertSponsor.Sponsor(UUID.randomUUID(), listing.getId(), null, null,
                    null, null, null, null, null, null, null, null, null, null));
        });

        assertThat(rows("shortlist_price_alerts", user)).isZero();
        assertThat(rows("alert_sponsor_exposures", user)).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE aggregate_id = :u").param("u", user.toString())
                .query(Long.class).single()).isZero();
    }

    private void assertDeletedAfterCommit(UUID user, String table, Runnable write) throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> writer = CompletableFuture.runAsync(
                () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                    write.run();
                    tx.flush();
                    written.countDown();
                    awaitQuietly(commit);
                }));
        try {
            assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
            userChanged(user, true);
            await().atMost(WAIT).until(() -> jdbc.sql(
                    "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
                    .query(Long.class).single() == 1);
        } finally {
            commit.countDown();
        }
        writer.get(10, TimeUnit.SECONDS);
        await().atMost(WAIT).until(() -> rows("deleted_users", user) == 1);
        assertThat(rows(table, user)).isZero();
    }

    private static BigDecimal dearer(ListingRef listing) {
        return listing.getPrice().multiply(BigDecimal.TWO);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(40, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private long rows(String table, UUID user) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE user_id = :u").param("u", user)
                .query(Long.class).single();
    }

    private int save(UUID user) throws Exception {
        return mvc.perform(put("/api/v1/shortlist/{id}", UUID.randomUUID()).header("Authorization", token(user)))
                .andReturn().getResponse().getStatus();
    }

    private int saveSearch(UUID user) throws Exception {
        return mvc.perform(post("/api/v1/saved-searches").header("Authorization", token(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Pune\",\"alertFrequency\":\"DAILY\",\"criteria\":{\"city\":\"Pune\"}}"))
                .andReturn().getResponse().getStatus();
    }

    private static String token(UUID user) {
        return TestTokens.bearer(TestTokens.user(user, Role.SEEKER));
    }

    private void view(UUID user) {
        ListingViewed view = new ListingViewed(UUID.randomUUID(), null, user, "u:" + user, "Pune", Instant.now());
        kafka.send(Topics.LISTING_VIEWS, view.listingId().toString(), codec.write(
                codec.envelope(EventTypes.LISTING_VIEWED, view.listingId().toString(), 0, view)));
    }

    /** As identity-service sends it for a disabled account: {@code deleted} tells a deletion from a deactivation. */
    private void userChanged(UUID user, boolean deleted) {
        kafka.send(Topics.USER, user.toString(), codec.write(codec.envelope(EventTypes.USER_UPDATED, user.toString(), 3,
                new UserChanged(user, null, deleted ? "Deleted user" : "Asha Rao", null, false, Role.SEEKER, false,
                        false, null, null, null, deleted))));
    }
}
