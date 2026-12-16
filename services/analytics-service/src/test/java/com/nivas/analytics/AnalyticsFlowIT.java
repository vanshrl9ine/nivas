package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.ListingViewed;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

/**
 * The whole point of this service, end to end: events in, dashboard out, with
 * no other service running.
 *
 * <p>Redelivery and out-of-order delivery are part of the input on purpose.
 * Both are normal for Kafka, and a dashboard that double counts a redelivered
 * view or lets an old snapshot overwrite a new one is wrong in a way no seller
 * would ever notice — which is why it has to be tested here.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, AnalyticsFlowIT.TopicsConfig.class })
class AnalyticsFlowIT {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Test
    void eventsBecomeAFunnelAndAPricePosition() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID rival = UUID.randomUUID();
        UUID locality = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        Instant now = Instant.now();

        // v2 first, then a late v1 with a different price: newest must win.
        send(Topics.LISTING, EventTypes.LISTING_CHANGED, listing, 2,
                snapshot(listing, owner, 2, locality, "12000000", "12000"));
        send(Topics.LISTING, EventTypes.LISTING_CHANGED, listing, 1,
                snapshot(listing, owner, 1, locality, "9000000", "9000"));

        // Five comparables in the same locality, so the locality-level figures apply.
        for (String perSqft : List.of("9000", "9500", "10000", "10500", "11000")) {
            UUID other = UUID.randomUUID();
            BigDecimal price = new BigDecimal(perSqft).multiply(BigDecimal.valueOf(1000));
            send(Topics.LISTING, EventTypes.LISTING_CHANGED, other, 1,
                    snapshot(other, rival, 1, locality, price.toPlainString(), perSqft));
        }

        // Nine views today, one of them delivered twice; one view ten days ago.
        String duplicated = envelope(EventTypes.LISTING_VIEWED, listing, 0,
                new ListingViewed(listing, owner, null, "viewer-0", "Pune", now));
        kafka.send(Topics.LISTING_VIEWS, listing.toString(), duplicated);
        kafka.send(Topics.LISTING_VIEWS, listing.toString(), duplicated);
        for (int i = 1; i < 9; i++) {
            send(Topics.LISTING_VIEWS, EventTypes.LISTING_VIEWED, listing, 0,
                    new ListingViewed(listing, owner, null, "viewer-" + i, "Pune", now));
        }
        send(Topics.LISTING_VIEWS, EventTypes.LISTING_VIEWED, listing, 0,
                new ListingViewed(listing, owner, null, "viewer-old", "Pune", now.minus(Duration.ofDays(10))));

        // Two leads today (one answered, via a later lead.updated), one 20 days ago.
        UUID answered = UUID.randomUUID();
        UUID unanswered = UUID.randomUUID();
        UUID old = UUID.randomUUID();
        Instant twentyDaysAgo = now.minus(Duration.ofDays(20));
        send(Topics.LEAD, EventTypes.LEAD_CREATED, listing, 0,
                new LeadEvent(answered, listing, owner, UUID.randomUUID(), "NEW", "Flat", "Pune", now, null, 1));
        send(Topics.LEAD, EventTypes.LEAD_CREATED, listing, 0,
                new LeadEvent(unanswered, listing, owner, UUID.randomUUID(), "NEW", "Flat", "Pune", now, null, 1));
        send(Topics.LEAD, EventTypes.LEAD_UPDATED, listing, 0,
                new LeadEvent(answered, listing, owner, null, "CONTACTED", "Flat", "Pune", now,
                        now.plus(Duration.ofMinutes(30)), 2));
        // A redelivered older event with the same timestamp: ordering by time
        // alone would move the lead back to NEW; its version says it is older.
        send(Topics.LEAD, EventTypes.LEAD_UPDATED, listing, 0,
                new LeadEvent(answered, listing, owner, null, "NEW", "Flat", "Pune", now, null, 1));
        send(Topics.LEAD, EventTypes.LEAD_CREATED, listing, 0,
                new LeadEvent(old, listing, owner, UUID.randomUUID(), "NEW", "Flat", "Pune", twentyDaysAgo, null, 1));

        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(count("SELECT coalesce(sum(views), 0) FROM listing_view_daily WHERE listing_id = :id", listing))
                    .isEqualTo(10);
            assertThat(count("SELECT coalesce(sum(leads), 0) FROM listing_lead_daily WHERE listing_id = :id", listing))
                    .isEqualTo(3);
            assertThat(count("SELECT count(*) FROM lead_facts WHERE listing_id = :id "
                    + "AND first_responded_at IS NOT NULL", listing)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM listing_facts WHERE status = 'ACTIVE' AND locality_id = :id",
                    locality)).isEqualTo(6);
        });
        // The stale v1 for the answered lead came after v2 on the same partition.
        // A marker sent behind it proves it has been consumed, so the status
        // check below is not just early.
        UUID marker = UUID.randomUUID();
        send(Topics.LEAD, EventTypes.LEAD_CREATED, listing, 0,
                new LeadEvent(marker, listing, owner, UUID.randomUUID(), "NEW", "Flat", "Pune",
                        now.minus(Duration.ofDays(400)), null, 1));
        await().atMost(WAIT).untilAsserted(() -> assertThat(
                count("SELECT count(*) FROM lead_facts WHERE lead_id = :id", marker)).isEqualTo(1));
        assertThat(jdbc.sql("SELECT status FROM lead_facts WHERE lead_id = :id").param("id", answered)
                .query(String.class).single()).isEqualTo("CONTACTED");

        // Both snapshots were consumed (the views topic proves the consumers are
        // running); the late v1 must not have replaced v2.
        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc
                .sql("SELECT price_per_sqft FROM listing_facts WHERE listing_id = :id").param("id", listing)
                .query(BigDecimal.class).single()).isEqualByComparingTo("12000"));

        String ownerToken = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));

        mvc.perform(get("/api/v1/analytics/listings/{id}/funnel", listing).header("Authorization", ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windows[0].days").value(7))
                .andExpect(jsonPath("$.windows[0].views").value(9))
                .andExpect(jsonPath("$.windows[0].leads").value(2))
                .andExpect(jsonPath("$.windows[0].respondedLeads").value(1))
                .andExpect(jsonPath("$.windows[0].conversionPercent").value(22.22))
                .andExpect(jsonPath("$.windows[0].responseRatePercent").value(50.0))
                .andExpect(jsonPath("$.windows[1].days").value(30))
                .andExpect(jsonPath("$.windows[1].views").value(10))
                .andExpect(jsonPath("$.windows[1].leads").value(3))
                .andExpect(jsonPath("$.windows[1].respondedLeads").value(1))
                .andExpect(jsonPath("$.windows[1].conversionPercent").value(30.0));

        // 12000 against 9000..11000: dearer than every comparable, 20% above the median.
        mvc.perform(get("/api/v1/analytics/listings/{id}/price-position", listing)
                        .header("Authorization", ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value("LOCALITY"))
                .andExpect(jsonPath("$.comparableListings").value(5))
                .andExpect(jsonPath("$.medianPricePerSqft").value(10000.0))
                .andExpect(jsonPath("$.percentile").value(100.0))
                .andExpect(jsonPath("$.band").value("ABOVE_MARKET"));

        // All six live listings are comparables for a new draft: p25 9625, p75 10875.
        mvc.perform(get("/api/v1/analytics/price-estimate")
                        .param("city", "pune")
                        .param("localityId", locality.toString())
                        .param("propertyType", "APARTMENT")
                        .param("bedrooms", "2")
                        .param("listingType", "SALE")
                        .param("areaSqft", "1000")
                        .header("Authorization", ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.comparableListings").value(6))
                .andExpect(jsonPath("$.low").value(9625000.0))
                .andExpect(jsonPath("$.high").value(10875000.0));

        // Someone else's listing is not theirs to look at.
        mvc.perform(get("/api/v1/analytics/listings/{id}/funnel", listing)
                        .header("Authorization", TestTokens.bearer(TestTokens.user(rival, Role.OWNER))))
                .andExpect(status().isForbidden());
    }

    private long count(String sql, UUID id) {
        return jdbc.sql(sql).param("id", id).query(Long.class).single();
    }

    private void send(String topic, String type, UUID key, long version, Object payload) {
        kafka.send(topic, key.toString(), envelope(type, key, version, payload));
    }

    private String envelope(String type, UUID aggregate, long version, Object payload) {
        return codec.write(codec.envelope(type, aggregate.toString(), version, payload));
    }

    private static ListingSnapshot snapshot(UUID id, UUID owner, long version, UUID locality, String price,
            String perSqft) {
        Instant now = Instant.now();
        return new ListingSnapshot(id, version, owner, PropertyStatus.ACTIVE,
                "2 BHK in Baner", "Bright and airy", ListingType.SALE, PropertyType.APARTMENT,
                null, null, null, null, List.of(),
                (short) 2, (short) 2, null, null, null, null, 1000, null,
                new BigDecimal(price), new BigDecimal(perSqft), null, null, null, false,
                locality, "baner-pune", "Baner", "Pune", "Maharashtra", "411045", null, null, null,
                null, false, 0, 3, null, 70,
                null, now, null, now, now);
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
        NewTopic leadTopic() {
            return TopicBuilder.name(Topics.LEAD).partitions(1).build();
        }
    }
}
