package com.nivas.savedsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;
import com.nivas.common.SignedTokens;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.listingref.TestListings;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3-10 (F-17, F-22): saved-search alerts as engagement-service asks for them.
 * The email itself is notification-service's (its {@code EmailRendererTest}
 * and {@code SmtpEmailIT} render these same parameters); here every case is
 * checked at the boundary: which {@code saved_search.alert} requests go into
 * the outbox, on which channels, with which cards and links.
 *
 * <p>search-service is an in-process stub that answers {@code /internal/search}
 * with the listings each test registers for its own city, so tests do not see
 * each other's homes.
 */
@RequiresDocker
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class, AlertEmailIT.TopicsConfig.class })
class AlertEmailIT {

    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SERVICE_TOKEN = TestTokens.service("engagement-service");

    /** city (lower case) → summaries the stub returns for it. */
    private static final Map<String, List<Map<String, Object>>> SEARCH_RESULTS = new ConcurrentHashMap<>();
    /** city (lower case) → the ALERT_EMAIL item the promoted stub returns, whatever is excluded. */
    private static final Map<String, Map<String, Object>> PROMOTED = new ConcurrentHashMap<>();
    /** Cities for which the promoted endpoint answers 503. */
    private static final java.util.Set<String> PROMOTED_DOWN = ConcurrentHashMap.newKeySet();
    /** city (lower case) → every promoted request engagement made for it. */
    private static final Map<String, List<JsonNode>> PROMOTED_REQUESTS = new ConcurrentHashMap<>();
    private static final HttpServer STUB = stub();

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        String base = "http://localhost:" + STUB.getAddress().getPort();
        registry.add("nivas.services.search", () -> base);
        registry.add("nivas.client.token-uri", () -> base + "/oauth2/token");
    }

    @AfterAll
    static void stop() {
        STUB.stop(0);
    }

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EventCodec codec;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private SignedTokens tokens;

    @Autowired
    private AlertLease lease;

    @Test
    void aMatchingListingGoingLiveRequestsOneInstantEmailAndInAppAlert() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        String searchId = save(user, "2 BHK rent " + city, "INSTANT", null, """
                {"city":"%s","listingType":"RENT","bedrooms":[2],"maxPrice":45000}""".formatted(city));

        UUID listing = UUID.randomUUID();
        golive(listing, city, "NVINST01", 42000);

        List<JsonNode> alerts = awaitAlerts(user, 2);
        assertThat(alerts).extracting(a -> a.get("channel").asString()).containsExactlyInAnyOrder("IN_APP", "EMAIL");
        for (JsonNode alert : alerts) {
            JsonNode params = alert.get("params");
            assertThat(alert.get("template").asString()).isEqualTo("saved_search.alert");
            assertThat(alert.get("recipientId").asString()).isEqualTo(user.toString());
            assertThat(params.get("savedSearchId").asString()).isEqualTo(searchId);
            assertThat(params.get("matchCount").asString()).isEqualTo("1");
            assertThat(params.get("homes.0.ref").asString()).isEqualTo("NVINST01");
            assertThat(params.get("homes.0.price").asString()).isEqualTo("₹42,000/month");
            assertThat(params.get("homes.0.badge").asString()).isEqualTo("New");
            assertThat(params.get("searchUrl").asString()).startsWith("/search?city=" + city);
            assertThat(params.get("manageUrl").asString()).isEqualTo("/saved-searches");
            assertNothingPersonal(params, user);
            assertThat(tokens.verify(SignedTokens.UNSUBSCRIBE, params.get("unsubscribeToken").asString()))
                    .hasValueSatisfying(claims -> assertThat(claims).containsEntry("s", searchId));
        }
        assertThat(alerts).extracting(a -> a.get("dedupeKey").asString())
                .allMatch(key -> key.startsWith("saved-search:" + searchId + ":listing:" + listing));
    }

    @Test
    void aDailySearchGetsOneDigestListingBothMatchesOnTheDailyRun() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        save(user, "Homes in " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        golive(first, city, "NVDAY001", 30000);
        golive(second, city, "NVDAY002", 31000);
        searchFinds(city, first, second);

        runAlerts("WEEKLY");
        runAlerts("INSTANT");
        assertThat(alertsFor(user)).as("nothing before the daily run").isEmpty();

        runAlerts("DAILY");
        List<JsonNode> alerts = awaitAlerts(user, 2);
        JsonNode email = alerts.stream().filter(a -> a.get("channel").asString().equals("EMAIL")).findFirst()
                .orElseThrow();
        assertThat(email.get("params").get("matchCount").asString()).isEqualTo("2");
        assertThat(List.of(email.get("params").get("homes.0.ref").asString(),
                email.get("params").get("homes.1.ref").asString())).containsExactlyInAnyOrder("NVDAY001", "NVDAY002");
        assertThat(email.get("params").get("totalCount").asString()).isEqualTo("2");
        assertThat(email.get("params").get("frequency").asString()).isEqualTo("DAILY");

        // The next run has nothing new: the same homes are never sent twice.
        runAlerts("DAILY");
        assertThat(alertsFor(user)).hasSize(2);
    }

    @Test
    void aWeeklySearchIsSentOnlyByTheWeeklyRunAndOffIsNeverSent() throws Exception {
        UUID weekly = UUID.randomUUID();
        UUID off = UUID.randomUUID();
        String city = city();
        save(weekly, "Weekly " + city, "WEEKLY", null, "{\"city\":\"%s\"}".formatted(city));
        save(off, "Off " + city, "OFF", null, "{\"city\":\"%s\"}".formatted(city));
        UUID listing = UUID.randomUUID();
        golive(listing, city, "NVWEEK01", 25000);
        searchFinds(city, listing);

        runAlerts("DAILY");
        runAlerts("INSTANT");
        assertThat(alertsFor(weekly)).isEmpty();

        runAlerts("WEEKLY");
        assertThat(awaitAlerts(weekly, 2)).extracting(a -> a.get("params").get("frequency").asString())
                .containsOnly("WEEKLY");
        assertThat(alertsFor(off)).isEmpty();
    }

    @Test
    void withEmailTurnedOffOnlyTheInAppAlertIsRequested() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        String id = save(user, "In-app only " + city, "INSTANT", "{\"email\":false,\"inApp\":true}",
                "{\"city\":\"%s\"}".formatted(city));
        mvc.perform(get("/api/v1/saved-searches").header("Authorization", bearer(user)))
                // DEC-108 f (W3-QA1-BE3-1): a personal read is private and not stored.
                .andExpect(header().stringValues("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$[0].id").value(id))
                .andExpect(jsonPath("$[0].alertFrequency").value("INSTANT"))
                .andExpect(jsonPath("$[0].channels.email").value(false))
                .andExpect(jsonPath("$[0].channels.inApp").value(true));

        golive(UUID.randomUUID(), city, "NVINAPP1", 20000);

        assertThat(awaitAlerts(user, 1)).extracting(a -> a.get("channel").asString()).containsExactly("IN_APP");
    }

    @Test
    void aCityOnlySearchHearsOfTheFirstListingInThatCity() throws Exception {
        UUID instant = UUID.randomUUID();
        UUID daily = UUID.randomUUID();
        String city = city();
        save(instant, "Notify me: " + city, "INSTANT", null, "{\"city\":\"%s\"}".formatted(city));
        save(daily, "Notify me daily: " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));

        UUID first = UUID.randomUUID();
        golive(first, city, "NVCITY01", 15000);
        searchFinds(city, first);

        assertThat(awaitAlerts(instant, 2)).allSatisfy(a -> assertThat(a.get("params").get("homes.0.ref").asString())
                .isEqualTo("NVCITY01"));
        runAlerts("DAILY");
        assertThat(awaitAlerts(daily, 2)).allSatisfy(a -> assertThat(a.get("params").get("homes.0.ref").asString())
                .isEqualTo("NVCITY01"));
    }

    @Test
    void unsubscribeLinksTurnAlertsOffWithoutSigningIn() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        String one = save(user, "First " + city, "INSTANT", null, "{\"city\":\"%s\"}".formatted(city));
        String two = save(user, "Second " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));
        String three = save(user, "Third " + city, "WEEKLY", null, "{\"city\":\"%s\"}".formatted(city));
        UUID stranger = UUID.randomUUID();
        String theirs = save(stranger, "Not yours " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));

        mvc.perform(get("/api/v1/saved-searches/unsubscribe/preview").param("t", token(two)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.searchName").value("Second " + city))
                .andExpect(jsonPath("$.scopes[0]").value("SEARCH"))
                .andExpect(jsonPath("$.scopes[1]").value("ALL"));
        assertThat(frequency(two)).as("GET changes nothing (DEC-16)").isEqualTo("DAILY");

        // RFC 8058 one-click: the form body mail clients send.
        mvc.perform(post("/api/v1/saved-searches/unsubscribe/one-click").param("t", token(one))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).content("List-Unsubscribe=One-Click"))
                .andExpect(status().isNoContent());
        assertThat(frequency(one)).isEqualTo("OFF");
        assertThat(frequency(two)).isEqualTo("DAILY");

        mvc.perform(post("/api/v1/saved-searches/unsubscribe").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"%s\",\"scope\":\"SEARCH\"}".formatted(token(two))))
                .andExpect(status().isNoContent());
        assertThat(frequency(two)).isEqualTo("OFF");
        assertThat(frequency(three)).isEqualTo("WEEKLY");

        mvc.perform(post("/api/v1/saved-searches/unsubscribe").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"%s\",\"scope\":\"ALL\"}".formatted(token(one))))
                .andExpect(status().isNoContent());
        assertThat(List.of(frequency(one), frequency(two), frequency(three))).containsOnly("OFF");
        assertThat(frequency(theirs)).as("someone else's searches are untouched").isEqualTo("DAILY");

        String tampered = token(theirs);
        tampered = tampered.substring(0, tampered.length() - 2) + (tampered.endsWith("A") ? "BB" : "AA");
        mvc.perform(post("/api/v1/saved-searches/unsubscribe").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"%s\",\"scope\":\"ALL\"}".formatted(tampered)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_token"));
        mvc.perform(get("/api/v1/saved-searches/unsubscribe/preview").param("t", "nonsense"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_token"));
        mvc.perform(post("/api/v1/saved-searches/unsubscribe/one-click"))
                .andExpect(status().isBadRequest());
        assertThat(frequency(theirs)).isEqualTo("DAILY");
    }

    @Test
    void onlyAnAdminCanRunAlertsAndOnlyForAFrequencyThatAlerts() throws Exception {
        mvc.perform(post("/api/v1/admin/alerts/run").param("frequency", "DAILY")
                        .header("Authorization", bearer(UUID.randomUUID())))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/alerts/run").param("frequency", "OFF").header("Authorization", admin()))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/admin/alerts/run").param("frequency", "DAILY").header("Authorization", admin()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.frequency").value("DAILY"));
    }

    @Test
    void aSponsoredHomeFollowsTheMatchesOnceAndNotAgainWithin24Hours() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        save(user, "2 BHK rent " + city, "DAILY", null, """
                {"city":"%s","listingType":"RENT","bedrooms":[2],"maxPrice":45000}""".formatted(city));
        UUID match = UUID.randomUUID();
        UUID sponsored = UUID.randomUUID();
        golive(match, city, "NVSPM001", 42000);
        golive(sponsored, city, "NVSPP001", 44000);
        searchFinds(city, match);
        UUID placement = promote(city, sponsored);

        runAlerts("DAILY");
        List<JsonNode> first = awaitAlerts(user, 2);
        assertThat(first).extracting(a -> a.get("channel").asString()).containsExactlyInAnyOrder("IN_APP", "EMAIL");
        for (JsonNode alert : first) {
            JsonNode params = alert.get("params");
            assertThat(params.get("homes.0.ref").asString()).isEqualTo("NVSPM001");
            assertThat(params.get("promotion.surface").asString()).isEqualTo("ALERT_EMAIL");
            assertThat(params.get("promotion.placementId").asString()).isEqualTo(placement.toString());
            assertThat(params.get("promotion.listingId").asString()).isEqualTo(sponsored.toString());
            // search's summary has no ref; the replica supplies it.
            assertThat(params.get("promotion.ref").asString()).isEqualTo("NVSPP001");
            assertThat(params.get("promotion.emailToken").asString()).isEqualTo("v1.email-" + placement);
            assertThat(params.get("promotion.inAppToken").asString()).isEqualTo("v1.inapp-" + placement);
            assertThat(params.get("promotion.priceText").asString()).isEqualTo("₹44,000/month");
            assertThat(params.get("promotion.price").asString()).isEqualTo("44000");
            assertThat(params.get("promotion.creativeSlot").asString()).isEqualTo("alert_email_1");
            assertNothingPersonal(params, user);
        }
        JsonNode asked = PROMOTED_REQUESTS.get(city.toLowerCase(Locale.ROOT)).getFirst();
        assertThat(asked.get("surfaces").get(0).asString()).isEqualTo("ALERT_EMAIL");
        assertThat(asked.get("excludeOwnerId").asString()).isEqualTo(user.toString());
        assertThat(asked.get("excludeListingIds")).extracting(JsonNode::asString).containsExactly(match.toString());
        assertThat(asked.get("criteria").get("city").asString()).isEqualTo(city);
        assertThat(asked.get("criteria").get("maxPrice").asInt()).isEqualTo(45000);
        assertThat(exposures(user)).isEqualTo(1);

        // A new match the next day, within 24 h: the alert goes, without P1.
        UUID next = UUID.randomUUID();
        golive(next, city, "NVSPM002", 41000);
        searchFinds(city, match, next);
        runAlerts("DAILY");
        List<JsonNode> second = awaitAlerts(user, 4).subList(2, 4);
        for (JsonNode alert : second) {
            assertThat(alert.get("params").get("homes.0.ref").asString()).isEqualTo("NVSPM002");
            assertThat(alert.get("params").has("promotion.placementId")).isFalse();
        }
        assertThat(exposures(user)).isEqualTo(1);
    }

    @Test
    void aSponsorThatIsAlreadyAMatchOrThatSearchDoesNotOfferIsNotShown() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        save(user, "Homes in " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));
        UUID both = UUID.randomUUID();
        golive(both, city, "NVSPB001", 30000);
        searchFinds(city, both);
        // This stub offers it even though it was excluded; engagement still never repeats a match.
        promote(city, both);

        UUID elsewhere = UUID.randomUUID();
        String otherCity = city();
        save(elsewhere, "Buy in " + otherCity, "DAILY", null, """
                {"city":"%s","listingType":"SALE"}""".formatted(otherCity));
        UUID home = UUID.randomUUID();
        golive(home, otherCity, "NVSPN001", 9000000);
        searchFinds(otherCity, home);

        runAlerts("DAILY");
        for (JsonNode alert : awaitAlerts(user, 2)) {
            assertThat(alert.get("params").get("homes.0.ref").asString()).isEqualTo("NVSPB001");
            assertThat(alert.get("params").has("promotion.placementId")).isFalse();
        }
        assertThat(PROMOTED_REQUESTS.get(city.toLowerCase(Locale.ROOT)).getFirst().get("excludeListingIds"))
                .extracting(JsonNode::asString).containsExactly(both.toString());
        for (JsonNode alert : awaitAlerts(elsewhere, 2)) {
            assertThat(alert.get("params").has("promotion.placementId")).isFalse();
        }
        assertThat(exposures(user) + exposures(elsewhere)).isZero();
    }

    @Test
    void withThePromotedEndpointDownAlertsStillGoOutWithoutASponsor() throws Exception {
        UUID daily = UUID.randomUUID();
        UUID instant = UUID.randomUUID();
        String city = city();
        PROMOTED_DOWN.add(city.toLowerCase(Locale.ROOT));
        save(daily, "Daily " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));
        save(instant, "Instant " + city, "INSTANT", null, "{\"city\":\"%s\"}".formatted(city));
        UUID listing = UUID.randomUUID();
        golive(listing, city, "NVDOWN01", 22000);
        searchFinds(city, listing);

        assertThat(awaitAlerts(instant, 2)).allSatisfy(a -> {
            assertThat(a.get("params").get("homes.0.ref").asString()).isEqualTo("NVDOWN01");
            assertThat(a.get("params").has("promotion.placementId")).isFalse();
        });
        runAlerts("DAILY");
        assertThat(awaitAlerts(daily, 2)).allSatisfy(a -> {
            assertThat(a.get("params").get("homes.0.ref").asString()).isEqualTo("NVDOWN01");
            assertThat(a.get("params").has("promotion.placementId")).isFalse();
        });
        assertThat(PROMOTED_REQUESTS.get(city.toLowerCase(Locale.ROOT))).as("search was asked").isNotEmpty();
    }

    /**
     * Review B3-W2-2: a seller who types a phone and an email into the title does not reach subscribers. Every home,
     * the sponsored one included, is named by the generated headline, in the email and the in-app alert.
     */
    @Test
    void aSellersTitleWithContactDetailsNeverReachesTheAlert() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        save(user, "Homes in " + city, "DAILY", null, "{\"city\":\"%s\"}".formatted(city));
        String title = "2BHK call 98765 43210 or ravi (at) mail (dot) com";
        UUID match = UUID.randomUUID();
        UUID sponsored = UUID.randomUUID();
        golive(match, city, "NVTTL001", 30000, title);
        golive(sponsored, city, "NVTTL002", 44000, title);
        SEARCH_RESULTS.put(city.toLowerCase(Locale.ROOT), List.of(Map.of("id", match.toString(), "title", title,
                "listingType", "RENT", "propertyType", "APARTMENT", "price", 30000, "bedrooms", 2,
                "localityName", "Koramangala", "city", city, "publishedAt", Instant.now().toString(),
                "priceDropPercent", 0)));
        promote(city, sponsored, title);

        runAlerts("DAILY");
        List<JsonNode> alerts = awaitAlerts(user, 2);
        assertThat(alerts).extracting(a -> a.get("channel").asString()).containsExactlyInAnyOrder("IN_APP", "EMAIL");
        String headline = "2 BHK Apartment for rent in Koramangala, " + city;
        for (JsonNode alert : alerts) {
            JsonNode params = alert.get("params");
            assertThat(params.get("headline").asString()).isEqualTo(headline);
            assertThat(params.get("homes.0.title").asString()).isEqualTo(headline);
            assertThat(params.get("promotion.title").asString()).isEqualTo(headline);
            assertThat(params.toString()).doesNotContain("98765").doesNotContain("43210").doesNotContain("ravi")
                    .doesNotContain("(at)");
            assertNothingPersonal(params, user);
        }
    }

    /**
     * Review B3-W2-4: while another instance holds a search, this instance's digest run skips it and moves nothing;
     * once released, the next run sends. An instance whose copy of the watermark is stale gets no lease.
     */
    @Test
    void aSearchAnotherInstanceIsAlertingIsLeftToIt() throws Exception {
        UUID user = UUID.randomUUID();
        String city = city();
        UUID searchId = UUID.fromString(save(user, "Homes in " + city, "DAILY", null,
                "{\"city\":\"%s\"}".formatted(city)));
        UUID home = UUID.randomUUID();
        golive(home, city, "NVLSE001", 30000);
        searchFinds(city, home);

        assertThat(lease.take(searchId, null)).as("the other instance").isTrue();
        assertThat(lease.take(searchId, null)).as("one holder at a time").isFalse();
        runAlerts("DAILY");
        assertThat(alertsFor(user)).isEmpty();
        assertThat(alerted(searchId)).isFalse();

        lease.release(searchId);
        runAlerts("DAILY");
        assertThat(awaitAlerts(user, 2)).allSatisfy(
                a -> assertThat(a.get("params").get("homes.0.ref").asString()).isEqualTo("NVLSE001"));
        assertThat(alerted(searchId)).isTrue();
        assertThat(lease.take(searchId, null)).as("a stale watermark").isFalse();
    }

    /**
     * BE3-19 (F-39, UAT-244 per DEC-65): a shortlisted home 2 % cheaper alerts each person who saved it, in the app
     * and by email, named by its headline; 0.5 % or a rise alerts nobody; a fourth drop in a day is held back.
     */
    @Test
    void shortlistedHomesThatGetCheaperAlertTheirWatchersUpToThreeADay() throws Exception {
        UUID watcher = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        String city = city();
        List<UUID> homes = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID home = UUID.randomUUID();
            golive(home, city, "NVPDR00" + i, 40000, "Call 98765 43210 now");
            mvc.perform(put("/api/v1/shortlist/{id}", home).header("Authorization", bearer(watcher)))
                    .andExpect(status().isNoContent());
            homes.add(home);
        }
        mvc.perform(put("/api/v1/shortlist/{id}", homes.get(0)).header("Authorization", bearer(other)))
                .andExpect(status().isNoContent());

        reprice(homes.get(0), "NVPDR000", 2, 39200);
        List<JsonNode> first = awaitAlerts(other, 2);
        assertThat(first).extracting(a -> a.get("channel").asString()).containsExactlyInAnyOrder("IN_APP", "EMAIL");
        for (JsonNode alert : first) {
            JsonNode params = alert.get("params");
            assertThat(alert.get("template").asString()).isEqualTo("shortlist.price_drop");
            assertThat(params.get("listingTitle").asString()).isEqualTo("2 BHK Apartment for rent");
            assertThat(params.get("price").asString()).isEqualTo("₹39,200/month");
            assertThat(params.get("url").asString()).isEqualTo("/properties/NVPDR000");
            assertThat(params.toString()).doesNotContain("98765");
        }
        awaitAlerts(watcher, 2);

        reprice(homes.get(1), "NVPDR001", 2, 39800); // 0.5 %
        reprice(homes.get(2), "NVPDR002", 2, 41000); // a rise
        reprice(homes.get(3), "NVPDR003", 2, 36000); // the second today
        reprice(homes.get(4), "NVPDR004", 2, 30000); // the third
        reprice(homes.get(1), "NVPDR001", 3, 38000); // the fourth: held back
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT version FROM listing_ref WHERE id = :id")
                .param("id", homes.get(1)).query(Long.class).single() == 3);
        List<JsonNode> all = alertsFor(watcher);
        assertThat(all).hasSize(6);
        assertThat(all).extracting(a -> a.get("params").get("listingId").asString())
                .doesNotContain(homes.get(2).toString())
                .contains(homes.get(0).toString(), homes.get(3).toString(), homes.get(4).toString());
        assertThat(alertsFor(other)).hasSize(2);
    }

    // ---- helpers -----------------------------------------------------------------------------

    /** A newer snapshot of a listing that {@link #golive} published, at another price. */
    private void reprice(UUID id, String ref, int version, int price) {
        Map<String, Object> fields = TestListings.with(TestListings.listing(id), "version", version, "price", price,
                "ref", ref);
        var snapshot = TestListings.snapshot(fields);
        kafka.send(Topics.LISTING, id.toString(), codec.write(
                codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), snapshot.version(), snapshot)));
    }

    private boolean alerted(UUID searchId) {
        return jdbc.sql("SELECT last_alerted_at IS NOT NULL FROM saved_searches WHERE id = :id")
                .param("id", searchId).query(Boolean.class).single();
    }

    /** Makes the promoted stub offer {@code listing} for {@code city}; returns its placement id. */
    private static UUID promote(String city, UUID listing) {
        return promote(city, listing, "Sponsored 2 BHK in " + city);
    }

    private static UUID promote(String city, UUID listing, String title) {
        UUID placement = UUID.randomUUID();
        Map<String, Object> summary = Map.of("id", listing.toString(), "title", title,
                "listingType", "RENT", "propertyType", "APARTMENT", "price", 44000, "bedrooms", 2,
                "localityName", "Koramangala", "city", city,
                "coverImageUrl", "https://media.nivas.test/l/" + listing + "/cover.jpg");
        PROMOTED.put(city.toLowerCase(Locale.ROOT), Map.of("surface", "ALERT_EMAIL", "position", 1,
                "creativeSlot", "alert_email_1", "placementId", placement.toString(),
                "emailToken", "v1.email-" + placement, "inAppToken", "v1.inapp-" + placement, "listing", summary));
        return placement;
    }

    private long exposures(UUID user) {
        return jdbc.sql("SELECT count(*) FROM alert_sponsor_exposures WHERE user_id = :u").param("u", user)
                .query(Long.class).single();
    }

    private String save(UUID user, String name, String frequency, String channels, String criteria)
            throws Exception {
        String body = "{\"name\":\"%s\",\"alertFrequency\":\"%s\",%s\"criteria\":%s}".formatted(name, frequency,
                channels == null ? "" : "\"channels\":" + channels + ",", criteria);
        String json = mvc.perform(post("/api/v1/saved-searches").header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.alertFrequency").value(frequency))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(json, "$.id");
    }

    private void golive(UUID id, String city, String ref, int price) {
        golive(id, city, ref, price, "2 BHK in " + city);
    }

    private void golive(UUID id, String city, String ref, int price, String title) {
        Map<String, Object> fields = TestListings.with(TestListings.listing(id), "city", city, "ref", ref,
                "price", price, "title", title, "coverImageUrl",
                "https://media.nivas.test/l/" + id + "/cover.jpg", "localitySlug", city.toLowerCase(Locale.ROOT));
        var snapshot = TestListings.snapshot(fields);
        kafka.send(Topics.LISTING, id.toString(), codec.write(
                codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), snapshot.version(), snapshot)));
        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc.sql("SELECT ref FROM listing_ref WHERE id = :id")
                .param("id", id).query(String.class).optional()).hasValue(ref));
    }

    private void searchFinds(String city, UUID... ids) {
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (UUID id : ids) {
            summaries.add(Map.of("id", id.toString(), "title", "2 BHK in " + city, "listingType", "RENT",
                    "price", 30000, "bedrooms", 2, "localityName", "Central", "city", city,
                    "publishedAt", Instant.now().toString(), "priceDropPercent", 0));
        }
        SEARCH_RESULTS.put(city.toLowerCase(Locale.ROOT), summaries);
    }

    private void runAlerts(String frequency) throws Exception {
        mvc.perform(post("/api/v1/admin/alerts/run").param("frequency", frequency).header("Authorization", admin()))
                .andExpect(status().isAccepted());
    }

    private List<JsonNode> awaitAlerts(UUID user, int count) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(alertsFor(user)).hasSize(count));
        // And no more arrive behind them.
        return alertsFor(user);
    }

    private List<JsonNode> alertsFor(UUID user) {
        return jdbc.sql("""
                SELECT payload ->> 'payload' FROM outbox_events
                WHERE topic = :topic AND aggregate_id = :user ORDER BY id""")
                .param("topic", Topics.NOTIFICATION).param("user", user.toString())
                .query(String.class).list().stream().map(JSON::readTree).toList();
    }

    private String frequency(String id) {
        return jdbc.sql("SELECT alert_frequency FROM saved_searches WHERE id = :id::uuid").param("id", id)
                .query(String.class).single();
    }

    private String token(String searchId) {
        return tokens.sign(SignedTokens.UNSUBSCRIBE, Map.of("s", searchId), SignedTokens.UNSUBSCRIBE_TTL);
    }

    /** No user id or email in any link, and no phone number anywhere. */
    private static void assertNothingPersonal(JsonNode params, UUID user) {
        for (String key : List.of("url", "manageUrl", "searchUrl")) {
            assertThat(params.get(key).asString()).doesNotContain(user.toString()).doesNotContain("@");
        }
        assertThat(params.toString()).doesNotContain(user.toString()).doesNotContainPattern("\\+?91\\d{10}");
    }

    private static String city() {
        return "City" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String bearer(UUID user) {
        return TestTokens.bearer(TestTokens.user(user, Role.SEEKER));
    }

    private static String admin() {
        return TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
    }

    private static HttpServer stub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/oauth2/token", exchange -> respond(exchange,
                    "{\"access_token\":\"" + SERVICE_TOKEN + "\",\"expires_in\":300}"));
            server.createContext("/internal/search", AlertEmailIT::search);
            server.createContext("/internal/search/promoted", AlertEmailIT::promoted);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void search(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
        String city = request.path("city").asString("").toLowerCase(Locale.ROOT);
        List<Map<String, Object>> content = SEARCH_RESULTS.getOrDefault(city, List.of());
        respond(exchange, JSON.writeValueAsString(Map.of("results", Map.of("content", content, "page", 0,
                "size", 6, "totalElements", content.size(), "totalPages", 1, "hasNext", false),
                "facets", Map.of(), "tookMillis", 1)));
    }

    private static void promoted(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
        String city = request.path("criteria").path("city").asString("").toLowerCase(Locale.ROOT);
        PROMOTED_REQUESTS.computeIfAbsent(city, c -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(request);
        if (PROMOTED_DOWN.contains(city)) {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
        }
        Map<String, Object> item = PROMOTED.get(city);
        respond(exchange, JSON.writeValueAsString(Map.of("alert", item == null ? List.of() : List.of(item))));
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicsConfig {
        @Bean
        NewTopic listingTopic() {
            return TopicBuilder.name(Topics.LISTING).partitions(1).build();
        }

        @Bean
        NewTopic notificationTopic() {
            return TopicBuilder.name(Topics.NOTIFICATION).partitions(1).build();
        }
    }
}
