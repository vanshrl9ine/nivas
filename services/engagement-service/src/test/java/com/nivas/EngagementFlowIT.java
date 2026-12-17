package com.nivas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.listingref.TestListings;
import com.nivas.messaging.EventCodec;
import com.nivas.web.AnonymousViewerKey;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

/**
 * The service end to end with nothing else running: listing snapshots and view
 * events in, shortlist and recently-viewed out, and an instant alert requested
 * through the outbox when a matching listing goes live.
 *
 * <p>search-service and listing-service are deliberately unreachable, so the
 * saved-search endpoints run on their degraded paths (new-match badge of zero)
 * and the shortlist renders purely from the replica — which is the claim this
 * service makes about itself.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class,
        EngagementFlowIT.TopicsConfig.class })
class EngagementFlowIT {

    private static final Duration WAIT = Duration.ofSeconds(30);
    /** The seller of the compared listing; it must never show in a compare payload (BE3-18). */
    private static final UUID OWNER = UUID.randomUUID();

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Test
    void snapshotsAndViewsBecomeAShortlistAndATrail() throws Exception {
        UUID user = UUID.randomUUID();
        String token = TestTokens.bearer(TestTokens.user(user, Role.SEEKER));
        UUID live = UUID.randomUUID();
        UUID rented = UUID.randomUUID();
        Instant now = Instant.now();

        // rented: v2 (RENTED) first, then a late v1 (ACTIVE). Newest must win.
        sendSnapshot(TestListings.with(TestListings.listing(live), "title", "Sunny 2 BHK", "ref", "NVCMP0001",
                "slug", "2-bhk-flat-for-rent-in-koramangala-bengaluru", "ownerId", OWNER.toString()));
        sendSnapshot(TestListings.with(TestListings.listing(rented), "version", 2, "status", "RENTED",
                "title", "Gone already"));
        sendSnapshot(TestListings.with(TestListings.listing(rented), "version", 1, "status", "ACTIVE"));

        // Views arrive out of order: the newer one (rented) is delivered first.
        sendView(new ListingViewed(rented, null, user, "u:" + user, "Bengaluru", now));
        sendView(new ListingViewed(live, null, user, "u:" + user, "Bengaluru", now.minusSeconds(60)));
        // And an anonymous visitor, keyed the way listing-service keys them.
        MockHttpServletRequest anonymous = new MockHttpServletRequest();
        anonymous.addHeader("User-Agent", "flow-test");
        String anonymousKey = AnonymousViewerKey.of(anonymous);
        sendView(new ListingViewed(live, null, null, anonymousKey, "Bengaluru", now));

        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(jdbc.sql("SELECT count(*) FROM listing_ref").query(Long.class).single()).isEqualTo(2);
            assertThat(jdbc.sql("SELECT status FROM listing_ref WHERE id = :id").param("id", rented)
                    .query(String.class).single()).isEqualTo("RENTED");
        });

        // Shortlist: both save; the rented one stays, marked unavailable.
        mvc.perform(put("/api/v1/shortlist/{id}", live).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"near the metro\"}"))
                .andExpect(status().isNoContent());
        mvc.perform(put("/api/v1/shortlist/{id}", rented).header("Authorization", token))
                .andExpect(status().isNoContent());
        // Saving twice is the same save.
        mvc.perform(put("/api/v1/shortlist/{id}", live).header("Authorization", token))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/shortlist").header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].listing.id").value(rented.toString()))
                .andExpect(jsonPath("$[0].listing.available").value(false))
                .andExpect(jsonPath("$[0].listing.status").value("RENTED"))
                .andExpect(jsonPath("$[1].listing.title").value("Sunny 2 BHK"))
                .andExpect(jsonPath("$[1].listing.available").value(true))
                .andExpect(jsonPath("$[1].note").value("near the metro"));

        mvc.perform(get("/api/v1/shortlist")).andExpect(status().isUnauthorized());

        // Recently viewed: ordered by when the view happened, not delivery order.
        await().atMost(WAIT).untilAsserted(() -> mvc.perform(get("/api/v1/me/recently-viewed")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(rented.toString()))
                .andExpect(jsonPath("$[0].available").value(false))
                .andExpect(jsonPath("$[1].id").value(live.toString())));

        await().atMost(WAIT).untilAsserted(() -> mvc.perform(get("/api/v1/me/recently-viewed")
                        .header("User-Agent", "flow-test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(live.toString())));

        // Compare is public and shows the off-market listing rather than failing.
        String compared = mvc.perform(get("/api/v1/compare").param("ids", live.toString(), rented.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.listings.length()").value(2))
                .andExpect(jsonPath("$.rows[0].label").value("Availability"))
                .andExpect(jsonPath("$.rows[0].differs").value(true))
                // DEC-05, DEC-112 b: no "Verified" row, and no card claims it.
                .andExpect(jsonPath("$.rows[?(@.label == 'Verified')]").isEmpty())
                .andExpect(jsonPath("$.listings[?(@.verified == true)]").isEmpty())
                // BE3-18 (F-38): each item links by ref and slug.
                .andExpect(jsonPath("$.listings[?(@.id == '" + live + "')].ref").value("NVCMP0001"))
                .andExpect(jsonPath("$.listings[?(@.id == '" + live + "')].slug")
                        .value("2-bhk-flat-for-rent-in-koramangala-bengaluru"))
                .andReturn().getResponse().getContentAsString();
        // ...and nothing about the seller: no owner id, phone number or email anywhere in the raw body.
        assertThat(compared).doesNotContain(OWNER.toString())
                .doesNotContainPattern("(?i)\"(owner|ownerId|phone|email|sellerPhone)\"")
                .doesNotContainPattern("\\+?91[ -]?[6-9][0-9]{4}[ -]?[0-9]{5}")
                .doesNotContainPattern("[\\w.+-]+@[\\w-]+\\.[\\w.]+");
    }

    @Test
    void aMatchingListingGoingLiveRequestsOneInstantAlert() throws Exception {
        UUID user = UUID.randomUUID();
        String token = TestTokens.bearer(TestTokens.user(user, Role.SEEKER));

        // search-service is down: the badge degrades to zero, the save still works.
        mvc.perform(post("/api/v1/saved-searches").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"2 BHK Bengaluru rentals","alertFrequency":"INSTANT",
                                 "criteria":{"city":"bengaluru","listingType":"RENT","bedrooms":[2],
                                             "maxPrice":35000}}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.newMatchCount").value(0));

        UUID matching = UUID.randomUUID();
        UUID tooDear = UUID.randomUUID();
        String event = envelope(TestListings.with(TestListings.listing(matching), "title", "Just listed"));
        kafka.send(Topics.LISTING, matching.toString(), event);
        // A redelivery of the same event must not alert twice.
        kafka.send(Topics.LISTING, matching.toString(), event);
        sendSnapshot(TestListings.with(TestListings.listing(tooDear), "price", 50000));

        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc
                .sql("SELECT count(*) FROM listing_ref WHERE id IN (:a, :b)")
                .param("a", matching).param("b", tooDear).query(Long.class).single()).isEqualTo(2));

        String recipient = user.toString();
        await().atMost(WAIT).untilAsserted(() -> {
            var alerts = jdbc.sql("""
                    SELECT payload ->> 'payload' FROM outbox_events
                    WHERE topic = :topic AND aggregate_id = :user
                    """).param("topic", Topics.NOTIFICATION).param("user", recipient)
                    .query(String.class).list();
            // One request per channel (BE3-10: email and in-app by default).
            assertThat(alerts).hasSize(2).allSatisfy(alert -> assertThat(alert)
                    .contains("saved_search.alert")
                    .contains(matching.toString())
                    .doesNotContain(tooDear.toString()));
            assertThat(alerts).anySatisfy(alert -> assertThat(alert).contains("\"channel\": \"EMAIL\""))
                    .anySatisfy(alert -> assertThat(alert).contains("\"channel\": \"IN_APP\""));
        });
    }

    private void sendSnapshot(Map<String, Object> fields) {
        kafka.send(Topics.LISTING, String.valueOf(fields.get("id")), envelope(fields));
    }

    private String envelope(Map<String, Object> fields) {
        var snapshot = TestListings.snapshot(fields);
        return codec.write(codec.envelope(EventTypes.LISTING_CHANGED, snapshot.id().toString(),
                snapshot.version(), snapshot));
    }

    private void sendView(ListingViewed view) {
        kafka.send(Topics.LISTING_VIEWS, view.listingId().toString(), codec.write(
                codec.envelope(EventTypes.LISTING_VIEWED, view.listingId().toString(), 0, view)));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsConfig {
        // Created up front so the listeners find their partitions immediately
        // rather than waiting on a metadata refresh after auto-creation.
        @Bean
        NewTopic listingTopic() {
            return TopicBuilder.name(Topics.LISTING).partitions(1).build();
        }

        @Bean
        NewTopic viewsTopic() {
            return TopicBuilder.name(Topics.LISTING_VIEWS).partitions(1).build();
        }

        @Bean
        NewTopic userTopic() {
            return TopicBuilder.name(Topics.USER).partitions(1).build();
        }

        @Bean
        NewTopic notificationTopic() {
            return TopicBuilder.name(Topics.NOTIFICATION).partitions(1).build();
        }
    }
}
