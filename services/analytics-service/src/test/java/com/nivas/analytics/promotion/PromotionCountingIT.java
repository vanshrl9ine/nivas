package com.nivas.analytics.promotion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.nivas.common.SignedTokens;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.PromotionEvent;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.json.JsonMapper;

/**
 * Promotion counting end to end (BE2-16, §3.11, PL-8/PL-9, DEC-31): the
 * beacon, link clicks through the website's edge, email events from Kafka,
 * leads credited to a clicked card, and the per-day stats monetization reads.
 *
 * <p>Every test uses its own placements, listings and client IP, so they do
 * not see each other's counts and can run in any order.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class,
        PromotionCountingIT.TopicsConfig.class })
class PromotionCountingIT {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String BROWSER =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";
    private static final String GOOGLEBOT =
            "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)";
    private static final AtomicInteger IPS = new AtomicInteger(10);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private SignedTokens tokens;

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    private final JsonMapper json = JsonMapper.builder().build();

    // -- the beacon ----------------------------------------------------------------------

    @Test
    void eachCardCountsOncePerPageViewAndBotsNotAtAll() throws Exception {
        UUID listing = liveListing(UUID.randomUUID());
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "SEARCH_TOP", 1, "WEB");
        String ip = nextIp();

        // Five page views each saw the card once.
        List<String> pageViews = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String pageView = UUID.randomUUID().toString();
            pageViews.add(pageView);
            beacon(pageView, BROWSER, ip, null, event(token, "IMPRESSION")).andExpect(status().isAccepted());
        }
        // Three of them report it again (a re-render, a retried beacon).
        for (int i = 0; i < 3; i++) {
            beacon(pageViews.get(i), BROWSER, ip, null, event(token, "IMPRESSION")).andExpect(status().isAccepted());
        }
        // Two crawler page views: accepted, never counted.
        for (int i = 0; i < 2; i++) {
            beacon(UUID.randomUUID().toString(), GOOGLEBOT, ip, null, event(token, "IMPRESSION"))
                    .andExpect(status().isAccepted());
        }
        // Two clicks, one of them reported twice.
        beacon(pageViews.get(0), BROWSER, ip, null, event(token, "CLICK")).andExpect(status().isAccepted());
        beacon(pageViews.get(0), BROWSER, ip, null, event(token, "CLICK")).andExpect(status().isAccepted());
        beacon(pageViews.get(1), BROWSER, ip, null, event(token, "CLICK")).andExpect(status().isAccepted());

        LocalDate today = LocalDate.now(IST);
        stats(placement, today, today)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].placementId").value(placement.toString()))
                .andExpect(jsonPath("$[0].days.length()").value(1))
                .andExpect(jsonPath("$[0].days[0].day").value(today.toString()))
                .andExpect(jsonPath("$[0].days[0].impressions").value(5))
                .andExpect(jsonPath("$[0].days[0].clicks").value(2))
                .andExpect(jsonPath("$[0].days[0].leads").value(0))
                .andExpect(jsonPath("$[0].days[0].eligible").value(true));

        // Nothing that identifies a person is kept with the counts (PL-9).
        assertThat(jdbc.sql("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_name IN ('promotion_seen', 'placement_daily', 'promotion_clicks',
                                     'promotion_event_keys', 'promotion_leads')
                  AND (column_name LIKE '%ip%' OR column_name LIKE '%user%' OR column_name LIKE '%viewer%'
                       OR column_name LIKE '%seeker%' OR column_name LIKE '%agent%')
                """).query(Long.class).single()).isZero();
        // The token itself is not kept either, only its hash.
        assertThat(jdbc.sql("SELECT count(*) FROM promotion_clicks WHERE token_hash = :hash")
                .param("hash", PromotionTokenReader.hash(token)).query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void aSellerLookingAtTheirOwnCardIsNotCounted() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID listing = liveListing(owner);
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "LOCALITY_TOP", 0, "WEB");
        String ip = nextIp();

        String ownerBearer = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
        beacon(UUID.randomUUID().toString(), BROWSER, ip, ownerBearer, event(token, "IMPRESSION"),
                event(token, "CLICK")).andExpect(status().isAccepted());
        assertThat(counted(placement, "impressions")).isZero();
        assertThat(counted(placement, "clicks")).isZero();

        String someoneElse = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER));
        beacon(UUID.randomUUID().toString(), BROWSER, ip, someoneElse, event(token, "IMPRESSION"))
                .andExpect(status().isAccepted());
        beacon(UUID.randomUUID().toString(), BROWSER, ip, null, event(token, "IMPRESSION"))
                .andExpect(status().isAccepted());
        assertThat(counted(placement, "impressions")).isEqualTo(2);
    }

    @Test
    void aBadTokenRefusesTheWholeBatchAndAMalformedBatchIsRefusedFirst() throws Exception {
        UUID listing = liveListing(UUID.randomUUID());
        UUID placement = UUID.randomUUID();
        String good = token(placement, listing, "SEARCH_TOP", 0, "WEB");
        String forged = good.substring(0, good.length() - 2) + (good.endsWith("AA") ? "BB" : "AA");
        String expired = SignedTokens.withDevSecrets(Clock.fixed(Instant.now().minus(Duration.ofDays(2)),
                ZoneOffset.UTC)).sign(SignedTokens.PROMO, claims(placement, listing, "SEARCH_TOP", 0, "WEB"),
                SignedTokens.PROMO_WEB_TTL);
        String otherPurpose = tokens.sign(SignedTokens.UNSUBSCRIBE,
                claims(placement, listing, "SEARCH_TOP", 0, "WEB"), Duration.ofHours(1));
        String ip = nextIp();

        for (String bad : List.of(forged, expired, otherPurpose, "not-a-token")) {
            beacon(UUID.randomUUID().toString(), BROWSER, ip, null, event(good, "IMPRESSION"), event(bad, "CLICK"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("invalid_token"));
        }
        assertThat(counted(placement, "impressions")).isZero();

        // Shape is checked before tokens: a malformed batch with a bad token is invalid_parameter.
        beacon("not-a-uuid", BROWSER, ip, null, event(forged, "IMPRESSION"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"));
        beacon(versionOne(UUID.randomUUID()), BROWSER, ip, null, event(good, "IMPRESSION"))
                .andExpect(jsonPath("$.code").value("invalid_parameter"));
        beacon(UUID.randomUUID().toString(), BROWSER, ip, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"));
        Map<String, String>[] eleven = repeat(event(good, "IMPRESSION"), 11);
        beacon(UUID.randomUUID().toString(), BROWSER, ip, null, eleven).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"));
        beacon(UUID.randomUUID().toString(), BROWSER, ip, null, event(good, "HOVER"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"));
        assertThat(counted(placement, "impressions")).isZero();
    }

    @Test
    void anAddressPastItsAllowanceIsNotCounted() throws Exception {
        UUID listing = liveListing(UUID.randomUUID());
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "SEARCH_SIDEBAR", 0, "WEB");
        String ip = nextIp();

        // 12 page views of 10 cards: the 120 the address may report in a minute.
        for (int i = 0; i < 12; i++) {
            beacon(UUID.randomUUID().toString(), BROWSER, ip, null, repeat(event(token, "IMPRESSION"), 10))
                    .andExpect(status().isAccepted());
        }
        // Each repeat in one page view counts once, so 12 so far.
        assertThat(counted(placement, "impressions")).isEqualTo(12);

        // The 121st event: accepted, not counted.
        beacon(UUID.randomUUID().toString(), BROWSER, ip, null, event(token, "IMPRESSION"))
                .andExpect(status().isAccepted());
        assertThat(counted(placement, "impressions")).isEqualTo(12);

        // Another address is not affected.
        beacon(UUID.randomUUID().toString(), BROWSER, nextIp(), null, event(token, "IMPRESSION"))
                .andExpect(status().isAccepted());
        assertThat(counted(placement, "impressions")).isEqualTo(13);
    }

    // -- link clicks through the website -----------------------------------------------------

    @Test
    void aLinkClickCountsOncePerTenMinutesAndOnlyThroughTheEdge() throws Exception {
        UUID listing = liveListing(UUID.randomUUID());
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "ALERT_EMAIL", 0, "EMAIL");

        // Straight from the internet, without the gateway's edge header: refused.
        click(token, "GET", BROWSER, false).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("edge_only"));
        assertThat(counted(placement, "clicks")).isZero();

        click(token, "GET", BROWSER, true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("LIVE"))
                .andExpect(jsonPath("$.ref").value(refOf(listing)))
                .andExpect(jsonPath("$.slug").value("2-bhk-apartment-for-sale-in-baner-pune-"
                        + refOf(listing).toLowerCase()))
                .andExpect(jsonPath("$.citySlug").value("pune"));
        click(token, "GET", BROWSER, true).andExpect(jsonPath("$.state").value("LIVE"));
        assertThat(counted(placement, "clicks")).isEqualTo(1);
        assertThat(countedFor(placement, "clicks", "EMAIL")).isEqualTo(1);

        // A link checker's HEAD and a crawler: answered, never counted.
        String second = token(placement, listing, "ALERT_EMAIL", 1, "EMAIL");
        click(second, "HEAD", BROWSER, true).andExpect(jsonPath("$.state").value("LIVE"));
        click(second, "GET", GOOGLEBOT, true).andExpect(jsonPath("$.state").value("LIVE"));
        assertThat(counted(placement, "clicks")).isEqualTo(1);

        click("forged." + token, "GET", BROWSER, true).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_token"));
    }

    @Test
    void aClickOnAListingThatHasGoneSendsTheVisitorToItsCity() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        publish(snapshot(listing, owner, 1, PropertyStatus.ACTIVE, Instant.now()));
        publish(snapshot(listing, owner, 2, PropertyStatus.SOLD, Instant.now()));
        await().atMost(WAIT).until(() -> "SOLD".equals(statusOf(listing)));
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "ALERT_EMAIL", 0, "EMAIL");

        click(token, "GET", BROWSER, true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("GONE"))
                .andExpect(jsonPath("$.citySlug").value("pune"))
                .andExpect(jsonPath("$.ref").doesNotExist())
                .andExpect(jsonPath("$.slug").doesNotExist());
        // A beacon click on it is dropped too (T-02).
        beacon(UUID.randomUUID().toString(), BROWSER, nextIp(), null, event(token, "CLICK"))
                .andExpect(status().isAccepted());
        assertThat(counted(placement, "clicks")).isZero();
    }

    // -- email events ---------------------------------------------------------------------

    @Test
    void anEmailEventDeliveredTwiceCountsOnce() throws Exception {
        UUID listing = UUID.randomUUID();
        UUID placement = UUID.randomUUID();
        Instant sentAt = Instant.now();
        PromotionEvent impression = new PromotionEvent(UUID.randomUUID(), placement, "ALERT_EMAIL", listing,
                "pune", PromotionEvent.Type.IMPRESSION, PromotionEvent.Channel.EMAIL, sentAt,
                "alert-" + placement + "-impression");
        sendPromotion(impression);
        sendPromotion(impression);
        // Redelivered with a new event id, same dedupe key: still once.
        sendPromotion(new PromotionEvent(UUID.randomUUID(), placement, "ALERT_EMAIL", listing, "pune",
                PromotionEvent.Type.IMPRESSION, PromotionEvent.Channel.EMAIL, sentAt,
                "alert-" + placement + "-impression"));
        // A marker behind them on the same partition proves they were all consumed.
        sendPromotion(new PromotionEvent(UUID.randomUUID(), placement, "ALERT_EMAIL", listing, "pune",
                PromotionEvent.Type.IMPRESSION, PromotionEvent.Channel.EMAIL, sentAt,
                "alert-" + placement + "-marker"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(counted(placement, "impressions")).isEqualTo(2));
        assertThat(countedFor(placement, "impressions", "EMAIL")).isEqualTo(2);
    }

    // -- leads (DEC-31) -------------------------------------------------------------------

    @Test
    void aLeadWithin24HoursOfTheClickCountsForThePlacement() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID listing = liveListing(owner);
        UUID other = UUID.randomUUID();
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "SEARCH_TOP", 0, "WEB");
        beacon(UUID.randomUUID().toString(), BROWSER, nextIp(), null, event(token, "CLICK"))
                .andExpect(status().isAccepted());

        Instant now = Instant.now();
        UUID credited = UUID.randomUUID();
        UUID wrongListing = UUID.randomUUID();
        lead(credited, listing, owner, now, token);
        lead(credited, listing, owner, now, token); // redelivered
        lead(wrongListing, other, owner, now, token);

        // An email token that has since expired, clicked 23 hours ago while it was
        // valid: the lead still counts, the window runs from the click (DEC-31).
        UUID emailPlacement = UUID.randomUUID();
        String oldToken = SignedTokens.withDevSecrets(Clock.fixed(now.minus(Duration.ofDays(31)), ZoneOffset.UTC))
                .sign(SignedTokens.PROMO, claims(emailPlacement, listing, "ALERT_EMAIL", 0, "EMAIL"),
                        SignedTokens.PROMO_EMAIL_TTL);
        Instant clickedAt = now.minus(Duration.ofHours(23));
        jdbc.sql("""
                INSERT INTO promotion_clicks (token_hash, placement_id, listing_id, channel, clicked_at, counted)
                VALUES (:hash, :placement, :listing, 'EMAIL', :at, true)
                """)
                .param("hash", PromotionTokenReader.hash(oldToken))
                .param("placement", emailPlacement)
                .param("listing", listing)
                .param("at", OffsetDateTime.ofInstant(clickedAt, ZoneOffset.UTC))
                .update();
        UUID late = UUID.randomUUID();
        UUID inTime = UUID.randomUUID();
        lead(late, listing, owner, clickedAt.plus(Duration.ofHours(25)), oldToken);
        lead(inTime, listing, owner, now, oldToken);

        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc
                .sql("SELECT count(*) FROM lead_facts WHERE lead_id IN (:a, :b, :c, :d)")
                .param("a", credited).param("b", wrongListing).param("c", late).param("d", inTime)
                .query(Long.class).single()).isEqualTo(4));
        assertThat(counted(placement, "leads")).isEqualTo(1);
        assertThat(counted(emailPlacement, "leads")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT lead_id FROM promotion_leads WHERE placement_id IN (:a, :b)")
                .param("a", placement).param("b", emailPlacement).query(UUID.class).list())
                .containsExactlyInAnyOrder(credited, inTime);
    }

    // -- stats ----------------------------------------------------------------------------

    @Test
    void statsListEveryDayAndMarkTheDaysTheListingCouldNotBeShown() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID listing = UUID.randomUUID();
        LocalDate today = LocalDate.now(IST);
        Instant threeDaysAgo = today.minusDays(3).atTime(12, 0).atZone(IST).toInstant();
        Instant yesterday = today.minusDays(1).atTime(12, 0).atZone(IST).toInstant();
        publish(snapshot(listing, owner, 1, PropertyStatus.ACTIVE, threeDaysAgo));
        publish(snapshot(listing, owner, 2, PropertyStatus.SOLD, yesterday));
        await().atMost(WAIT).until(() -> "SOLD".equals(statusOf(listing)));

        UUID placement = UUID.randomUUID();
        UUID unseen = UUID.randomUUID();
        beacon(UUID.randomUUID().toString(), BROWSER, nextIp(), null,
                event(token(placement, listing, "SEARCH_TOP", 2, "WEB"), "IMPRESSION"))
                .andExpect(status().isAccepted());

        mvc.perform(get("/internal/analytics/placements/stats")
                        .param("ids", placement + "," + unseen)
                        .param("from", today.minusDays(3).toString())
                        .param("to", today.toString())
                        .header(HttpHeaders.AUTHORIZATION, service()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].days.length()").value(4))
                .andExpect(jsonPath("$[0].days[0].day").value(today.minusDays(3).toString()))
                .andExpect(jsonPath("$[0].days[0].eligible").value(true))
                .andExpect(jsonPath("$[0].days[1].eligible").value(true))
                .andExpect(jsonPath("$[0].days[2].eligible").value(false))
                .andExpect(jsonPath("$[0].days[3].eligible").value(false))
                .andExpect(jsonPath("$[0].days[3].impressions").value(1))
                .andExpect(jsonPath("$[1].placementId").value(unseen.toString()))
                .andExpect(jsonPath("$[1].days[3].impressions").value(0))
                .andExpect(jsonPath("$[1].days[3].eligible").value(true));

        mvc.perform(get("/internal/analytics/placements/stats").param("from", today.toString())
                        .param("to", today.toString()).header(HttpHeaders.AUTHORIZATION, service()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_parameter"));
        mvc.perform(get("/internal/analytics/placements/stats").param("ids", placement.toString())
                        .param("from", today.toString()).param("to", today.minusDays(1).toString())
                        .header(HttpHeaders.AUTHORIZATION, service()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_parameter"));
        mvc.perform(get("/internal/analytics/placements/stats").param("ids", "nope")
                        .param("from", today.toString()).param("to", today.toString())
                        .header(HttpHeaders.AUTHORIZATION, service()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_parameter"));
        // Not for sellers, not for the public.
        mvc.perform(get("/internal/analytics/placements/stats").param("ids", placement.toString())
                        .param("from", today.toString()).param("to", today.toString()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/analytics/placements/stats").param("ids", placement.toString())
                        .param("from", today.toString()).param("to", today.toString())
                        .header(HttpHeaders.AUTHORIZATION, TestTokens.bearer(TestTokens.user(owner, Role.OWNER))))
                .andExpect(status().isForbidden());
    }

    @Test
    void thePurgeForgetsPageViewsAndClicksAfter48Hours(@Autowired PromotionService promotions) throws Exception {
        UUID listing = liveListing(UUID.randomUUID());
        UUID placement = UUID.randomUUID();
        String token = token(placement, listing, "SIMILAR_RAIL", 0, "WEB");
        String pageView = UUID.randomUUID().toString();
        beacon(pageView, BROWSER, nextIp(), null, event(token, "IMPRESSION"), event(token, "CLICK"))
                .andExpect(status().isAccepted());
        OffsetDateTime old = OffsetDateTime.now(ZoneOffset.UTC).minusHours(49);
        jdbc.sql("UPDATE promotion_seen SET seen_at = :old WHERE placement_id = :p").param("old", old)
                .param("p", placement).update();
        jdbc.sql("UPDATE promotion_clicks SET clicked_at = :old WHERE placement_id = :p").param("old", old)
                .param("p", placement).update();

        assertThat(promotions.purge()).isGreaterThanOrEqualTo(3);
        assertThat(jdbc.sql("SELECT count(*) FROM promotion_seen WHERE placement_id = :p").param("p", placement)
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM promotion_clicks WHERE placement_id = :p").param("p", placement)
                .query(Long.class).single()).isZero();
        // The daily counts stay.
        assertThat(counted(placement, "impressions")).isEqualTo(1);
        assertThat(counted(placement, "clicks")).isEqualTo(1);
    }

    // -- helpers ------------------------------------------------------------------------------

    private ResultActions beacon(String pageViewId, String userAgent, String ip, String bearer,
            Map<String, String>... events) throws Exception {
        var request = post("/api/v1/analytics/promotion-events")
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.USER_AGENT, userAgent)
                .header("X-Forwarded-For", ip)
                .content(json.writeValueAsString(Map.of("pageViewId", pageViewId, "events", List.of(events))));
        if (bearer != null) {
            request.header(HttpHeaders.AUTHORIZATION, bearer);
        }
        return mvc.perform(request);
    }

    private ResultActions click(String token, String method, String userAgent, boolean edge) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("userAgent", userAgent);
        body.put("method", method);
        var request = post("/api/v1/analytics/promotion-clicks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body));
        if (edge) {
            request.header("X-Nivas-Edge-Trusted", "true");
        }
        return mvc.perform(request);
    }

    private ResultActions stats(UUID placement, LocalDate from, LocalDate to) throws Exception {
        return mvc.perform(get("/internal/analytics/placements/stats")
                .param("ids", placement.toString())
                .param("from", from.toString())
                .param("to", to.toString())
                .header(HttpHeaders.AUTHORIZATION, service()));
    }

    private static String service() {
        return TestTokens.bearer(TestTokens.service("monetization-service"));
    }

    private static Map<String, String> event(String token, String type) {
        return Map.of("token", token, "type", type);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String>[] repeat(Map<String, String> event, int times) {
        Map<String, String>[] events = new Map[times];
        java.util.Arrays.fill(events, event);
        return events;
    }

    private String token(UUID placement, UUID listing, String surface, int position, String channel) {
        Duration ttl = "WEB".equals(channel) ? SignedTokens.PROMO_WEB_TTL : SignedTokens.PROMO_EMAIL_TTL;
        return tokens.sign(SignedTokens.PROMO, claims(placement, listing, surface, position, channel), ttl);
    }

    private static Map<String, Object> claims(UUID placement, UUID listing, String surface, int position,
            String channel) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("p", placement.toString());
        claims.put("s", surface);
        claims.put("l", listing.toString());
        claims.put("k", "pune");
        claims.put("n", position);
        claims.put("c", channel);
        return claims;
    }

    private static String nextIp() {
        int n = IPS.incrementAndGet();
        return "203.0." + (n / 250) + "." + (n % 250 + 1);
    }

    private long counted(UUID placement, String column) {
        return jdbc.sql("SELECT coalesce(sum(" + column + "), 0) FROM placement_daily WHERE placement_id = :p")
                .param("p", placement).query(Long.class).single();
    }

    private long countedFor(UUID placement, String column, String channel) {
        return jdbc.sql("SELECT coalesce(sum(" + column + "), 0) FROM placement_daily "
                + "WHERE placement_id = :p AND channel = :c")
                .param("p", placement).param("c", channel).query(Long.class).single();
    }

    private UUID liveListing(UUID owner) {
        UUID listing = UUID.randomUUID();
        publish(snapshot(listing, owner, 1, PropertyStatus.ACTIVE, Instant.now()));
        await().atMost(WAIT).until(() -> "ACTIVE".equals(statusOf(listing)));
        return listing;
    }

    private String statusOf(UUID listing) {
        return jdbc.sql("SELECT status FROM listing_facts WHERE listing_id = :id").param("id", listing)
                .query(String.class).optional().orElse(null);
    }

    /** A listing's public reference, made up from its id for these tests. */
    private static String refOf(UUID listing) {
        return "NV" + listing.toString().replace("-", "").substring(0, 8).toUpperCase();
    }

    private void publish(ListingSnapshot snapshot) {
        kafka.send(Topics.LISTING, snapshot.id().toString(), codec.write(codec.envelope(EventTypes.LISTING_CHANGED,
                snapshot.id().toString(), snapshot.version(), snapshot)));
    }

    private void sendPromotion(PromotionEvent event) {
        kafka.send(Topics.PROMOTION, event.placementId().toString(), codec.write(codec.envelope(
                EventTypes.PROMOTION_RECORDED, event.placementId().toString(), 0, event)));
    }

    private void lead(UUID leadId, UUID listing, UUID owner, Instant createdAt, String token) {
        LeadEvent lead = new LeadEvent(leadId, listing, owner, UUID.randomUUID(), "NEW", "Flat", "Pune",
                createdAt, null, 1, LeadEvent.Source.ENQUIRY, true, token);
        kafka.send(Topics.LEAD, listing.toString(), codec.write(codec.envelope(EventTypes.LEAD_CREATED,
                leadId.toString(), 1, lead)));
    }

    private static ListingSnapshot snapshot(UUID id, UUID owner, long version, PropertyStatus status,
            Instant updatedAt) {
        return new ListingSnapshot(id, version, owner, status,
                "2 BHK in Baner", "Bright and airy", ListingType.SALE, PropertyType.APARTMENT,
                null, null, null, null, List.of(),
                (short) 2, (short) 2, null, null, null, null, 1000, null,
                new BigDecimal("9000000"), new BigDecimal("9000"), null, null, null, false,
                UUID.randomUUID(), "baner-pune", "Baner", "Pune", "Maharashtra", "411045", null, null, null,
                null, false, 0, 3, null, 70,
                null, updatedAt, null, updatedAt, updatedAt,
                refOf(id), "2-bhk-apartment-for-sale-in-baner-pune-" + refOf(id).toLowerCase(), "pune",
                "baner", null, null, null, false);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsConfig {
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

        @Bean
        NewTopic promotionTopic() {
            return TopicBuilder.name(Topics.PROMOTION).partitions(1).build();
        }
    }

    /** The same UUID with its version nibble set to 1 (index 14 of the canonical string), so it is never a v4. */
    private static String versionOne(UUID uuid) {
        StringBuilder text = new StringBuilder(uuid.toString());
        text.setCharAt(14, '1');
        return text.toString();
    }
}
