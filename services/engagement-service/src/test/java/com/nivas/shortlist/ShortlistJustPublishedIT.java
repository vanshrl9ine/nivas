package com.nivas.shortlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.listingref.ListingClient;
import com.nivas.listingref.ListingReplica;
import com.nivas.listingref.TestListings;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

/**
 * RC4-QA1-BE3-1: saving a listing in the second before its events reach the
 * replica. listing-service, which already knows it is live, is a stand-in.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
class ShortlistJustPublishedIT {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @MockitoBean
    private ListingClient listingClient;

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ListingReplica replica;

    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void aListingTheReplicaStillHasAsADraftIsSaved() throws Exception {
        UUID listing = UUID.randomUUID();
        send(TestListings.with(TestListings.listing(listing), "version", 1, "status", "DRAFT", "publishedAt", null));
        await().atMost(WAIT).until(() -> "DRAFT".equals(replicaStatus(listing)));
        listingServiceSays(TestListings.with(TestListings.listing(listing), "version", 3));

        assertThat(save(UUID.randomUUID(), listing)).isEqualTo(204);
    }

    /** The save stores the listing first; its event is still what tells the people waiting for one like it. */
    @Test
    void savingAnUnknownListingRendersItAndDoesNotSwallowItsAlert() throws Exception {
        UUID watcher = UUID.randomUUID();
        mvc.perform(post("/api/v1/saved-searches").header("Authorization", token(watcher))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"2 BHK Bengaluru rentals","alertFrequency":"INSTANT",
                                 "criteria":{"city":"bengaluru","listingType":"RENT","bedrooms":[2],
                                             "maxPrice":35000}}
                                """))
                .andExpect(status().isCreated());
        UUID listing = UUID.randomUUID();
        Map<String, Object> live = TestListings.with(TestListings.listing(listing), "version", 3);
        listingServiceSays(live);

        UUID seeker = UUID.randomUUID();
        assertThat(save(seeker, listing)).isEqualTo(204);
        mvc.perform(get("/api/v1/shortlist").header("Authorization", token(seeker)))
                .andExpect(jsonPath("$[0].listing.available").value(true));
        assertThat(alerts(watcher)).isZero();

        send(live);
        await().atMost(WAIT).untilAsserted(() -> assertThat(alerts(watcher)).as("in-app and email").isEqualTo(2));
        // A later edit of the same live listing is not news.
        send(TestListings.with(TestListings.listing(listing), "version", 4, "title", "Edited"));
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT version FROM listing_ref WHERE id = :id")
                .param("id", listing).query(Long.class).single() == 4);
        assertThat(alerts(watcher)).isEqualTo(2);
    }

    /** The consumer is part-way through inserting the same listing: the save waits for it instead of colliding. */
    @Test
    void aSaveDuringTheConsumersInsertIsNotAConflict() throws Exception {
        UUID listing = UUID.randomUUID();
        Map<String, Object> live = TestListings.listing(listing);
        listingServiceSays(live);
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> consumer = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                replica.apply(TestListings.snapshot(live));
                tx.flush();
                inserted.countDown();
                awaitQuietly(commit);
            }));
            assertThat(inserted.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Integer> saved = pool.submit(() -> save(UUID.randomUUID(), listing));
            // Commit only once the save is really waiting on the consumer's lock.
            await().atMost(WAIT).until(() -> jdbc.sql(
                    "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
                    .query(Long.class).single() == 1);
            commit.countDown();
            consumer.get(10, TimeUnit.SECONDS);
            assertThat(saved.get(10, TimeUnit.SECONDS)).isEqualTo(204);
        }
    }

    @Test
    void aDoubleTappedHeartIsOneSave() throws Exception {
        UUID seeker = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        listingServiceSays(TestListings.listing(listing));
        List<Future<Integer>> taps = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            CountDownLatch go = new CountDownLatch(1);
            for (int i = 0; i < 8; i++) {
                taps.add(pool.submit(() -> {
                    go.await();
                    return save(seeker, listing);
                }));
            }
            go.countDown();
            for (Future<Integer> tap : taps) {
                assertThat(tap.get(20, TimeUnit.SECONDS)).isEqualTo(204);
            }
        }
        assertThat(jdbc.sql("SELECT count(*) FROM shortlists WHERE user_id = :user").param("user", seeker)
                .query(Long.class).single()).isEqualTo(1);
    }

    private int save(UUID user, UUID listing) throws Exception {
        return mvc.perform(put("/api/v1/shortlist/{id}", listing).header("Authorization", token(user)))
                .andReturn().getResponse().getStatus();
    }

    private static String token(UUID user) {
        return TestTokens.bearer(TestTokens.user(user, Role.SEEKER));
    }

    private void listingServiceSays(Map<String, Object> fields) {
        var snapshot = TestListings.snapshot(fields);
        when(listingClient.snapshot(snapshot.id())).thenReturn(new ListingClient.Lookup(Optional.of(snapshot), true));
    }

    private void send(Map<String, Object> fields) {
        var snapshot = TestListings.snapshot(fields);
        kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(codec.envelope(EventTypes.LISTING_CHANGED,
                snapshot.id().toString(), snapshot.version(), snapshot)));
    }

    private String replicaStatus(UUID listing) {
        return jdbc.sql("SELECT status FROM listing_ref WHERE id = :id").param("id", listing).query(String.class)
                .optional().orElse(null);
    }

    private long alerts(UUID user) {
        return jdbc.sql("""
                SELECT count(*) FROM outbox_events WHERE topic = :topic AND aggregate_id = :user
                  AND payload ->> 'payload' LIKE '%saved_search.alert%'
                """).param("topic", Topics.NOTIFICATION).param("user", user.toString()).query(Long.class).single();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
