package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import com.nivas.contracts.events.UserChanged;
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
        "spring.config.import=classpath:nivas-test.yml" })
@AutoConfigureMockMvc
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ExtendWith(OutputCaptureExtension.class)
class LeadFlowIT {

    /**
     * listing-service stand-in: {@code /internal/listings/{id}/contact} (BE3-15) answers PUBLIC unless a test
     * says otherwise; the snapshot fallback {@code /internal/listings/{id}} answers 503 ("unreachable").
     */
    static final Set<UUID> PRIVATE_ADDRESS = ConcurrentHashMap.newKeySet();
    /** Listings whose seller takes enquiries only (F-46). */
    static final Set<UUID> ENQUIRIES_ONLY = ConcurrentHashMap.newKeySet();
    static final Set<UUID> CONTACT_FAILING = ConcurrentHashMap.newKeySet();
    /** Ids listing-service answers 404 for (otherwise its snapshot endpoint is "unreachable", 503). */
    static final Set<UUID> UNKNOWN_LISTINGS = ConcurrentHashMap.newKeySet();
    /**
     * identity-service stand-in (DEC-108 b): {@code /internal/users/{id}/phone-verification} answers what this
     * map says, 404 for anyone not in it, and after a 1.5 s pause for ids in {@link #IDENTITY_SLOW}.
     */
    static final Map<UUID, Boolean> IDENTITY_PHONE_VERIFIED = new ConcurrentHashMap<>();
    static final Set<UUID> IDENTITY_SLOW = ConcurrentHashMap.newKeySet();
    static final List<UUID> IDENTITY_ASKED = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final HttpServer LISTING = listingStub();

    @DynamicPropertySource
    static void listingService(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + LISTING.getAddress().getPort();
        registry.add("nivas.services.listing", () -> base);
        registry.add("nivas.services.identity", () -> base);
        registry.add("nivas.client.token-uri", () -> base + "/oauth2/token");
    }

    @AfterAll
    static void stopListing() {
        LISTING.stop(0);
    }

    private static HttpServer listingStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                Matcher contact = Pattern.compile("^/internal/listings/([0-9a-f-]{36})/contact$").matcher(path);
                Matcher phoneCheck = Pattern.compile("^/internal/users/([0-9a-f-]{36})/phone-verification$")
                        .matcher(path);
                int status = 503;
                String json = "{}";
                if (phoneCheck.matches()) {
                    UUID id = UUID.fromString(phoneCheck.group(1));
                    IDENTITY_ASKED.add(id);
                    if (IDENTITY_SLOW.contains(id)) {
                        try {
                            Thread.sleep(1500);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    Boolean verified = IDENTITY_PHONE_VERIFIED.get(id);
                    status = verified == null ? 404 : 200;
                    json = verified == null ? "{\"code\":\"user_not_found\"}"
                            : "{\"userId\":\"" + id + "\",\"phoneVerified\":" + verified + "}";
                } else if (path.equals("/oauth2/token")) {
                    status = 200;
                    json = "{\"access_token\":\"" + TestTokens.service("lead-service")
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
                } else if (path.startsWith("/internal/listings/") && UNKNOWN_LISTINGS.stream()
                        .anyMatch(id -> path.equals("/internal/listings/" + id))) {
                    status = 404;
                } else if (contact.matches()) {
                    UUID id = UUID.fromString(contact.group(1));
                    if (CONTACT_FAILING.contains(id)) {
                        status = 500;
                    } else {
                        status = 200;
                        json = "{\"status\":\"ACTIVE\",\"contactPreference\":\""
                                + (ENQUIRIES_ONLY.contains(id) ? "ENQUIRY_ONLY" : "PHONE_AND_ENQUIRY")
                                + "\",\"addressVisibility\":\""
                                + (PRIVATE_ADDRESS.contains(id) ? "PRIVATE" : "PUBLIC")
                                + "\",\"addressLine\":\"14, 3rd Main, HSR Layout\",\"pincode\":\"560102\"}";
                    }
                }
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            // Several threads, so a slow identity answer does not hold up the other stubs.
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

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

        // Same seeker, same listing, minutes later: added to the first lead (BE3-05: 200, deduplicated).
        mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .header("Authorization", userToken)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(leadId))
                .andExpect(jsonPath("$.deduplicated").value(true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, listingId))
                .isEqualTo(1L);

        List<Map<String, Object>> outbox = jdbc.queryForList("""
                SELECT topic, event_type, aggregate_id, payload::text AS payload FROM outbox_events
                WHERE payload -> 'payload' ->> 'leadId' = ?
                   OR payload -> 'payload' -> 'params' ->> 'leadId' = ?
                ORDER BY id""", leadId, leadId);
        assertThat(outbox).hasSize(7);
        assertThat(outbox.get(0))
                .containsEntry("topic", Topics.LEAD)
                .containsEntry("event_type", EventTypes.LEAD_CREATED)
                .containsEntry("aggregate_id", listingId.toString());
        // BE3-17: the signed-in seeker's receipt, in the app and by email: nothing about the seller, not even
        // the seller's own title.
        assertThat(outbox.subList(5, 7)).extracting(row -> (String) row.get("payload")).satisfiesExactly(
                inApp -> assertThat(inApp).contains("\"channel\": \"IN_APP\"",
                        "\"dedupeKey\": \"lead:" + leadId + ":enquiry_sent\""),
                email -> assertThat(email).contains("\"channel\": \"EMAIL\"",
                        "\"dedupeKey\": \"lead:" + leadId + ":enquiry_sent:email\""));
        assertThat(outbox.subList(5, 7)).allSatisfy(row -> assertThat((String) row.get("payload"))
                .contains("\"template\": \"lead.enquiry_sent\"", "\"recipientId\": \"" + seekerId + "\"",
                        "\"city\": \"Bengaluru\"")
                .doesNotContain(ownerId.toString(), "2BHK in Indiranagar", "leadPhone", "asha@example.test"));
        assertThat((String) outbox.get(0).get("payload"))
                .contains(ownerId.toString(), seekerId.toString(), "2BHK in Indiranagar")
                // Contact details stay in lead-service.
                .doesNotContain("asha@example.test", "9876543210");
        // The seller's alert on each channel, with who asked and how to call back
        // (theirs alone to see), but never the buyer's email.
        assertSellerAlerts(outbox.subList(1, 5), "lead.new", ownerId, "lead:" + leadId + ":owner");
        assertThat(outbox.subList(1, 5)).allSatisfy(row -> assertThat((String) row.get("payload"))
                .contains("\"leadName\": \"Asha\"", "\"leadPhone\": \"+919876543210\"",
                        "\"message\": \"Still available?\"", "\"url\": \"/dashboard/leads\"")
                .doesNotContain("asha@example.test"));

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
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(leadId))
                .andExpect(jsonPath("$[0].type").value("ENQUIRY"))
                .andExpect(jsonPath("$[0].message").value("Visit Sunday?"))
                .andExpect(jsonPath("$[0].listing.id").value(listingId.toString()))
                .andExpect(jsonPath("$[0].listing.title").value("3BHK in Baner"))
                .andExpect(jsonPath("$[0].listing.live").value(true))
                .andExpect(jsonPath("$[0].revealedPhone").doesNotExist())
                .andExpect(jsonPath("$[0].createdAt").exists())
                .andExpect(jsonPath("$[0].status").doesNotExist());

        mvc.perform(get("/api/v1/me/enquiries")).andExpect(status().isUnauthorized());
    }

    /** BE3-03 (§3.5, DEC-01): who may see a seller's number, what it costs, and what the seller gets. */
    @Test
    void aVerifiedBuyerRevealsTheSellersNumberOnceAndTheSellerGetsALead(CapturedOutput output) throws Exception {
        UUID listingId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID unverifiedId = UUID.randomUUID();
        publishUser(new UserChanged(sellerId, "priya@example.test", "Priya Sharma", "+919876543210", true,
                Role.OWNER, true, true, null, null, null), 1);
        publishUser(new UserChanged(buyerId, null, "Arjun Rao", "+919812300001", true, Role.SEEKER, true, false,
                null, null, null), 1);
        publishUser(new UserChanged(unverifiedId, "u@example.test", "Una", "+919812300002", false, Role.SEEKER,
                true, false, null, null, null), 1);
        publish(snapshot(listingId, sellerId, 1, PropertyStatus.ACTIVE, "2BHK in HSR Layout"));
        awaitReplicated(listingId, sellerId, buyerId, unverifiedId);

        mvc.perform(post(REVEAL, listingId)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthenticated"));
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(unverifiedId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("phone_verification_required"));
        // Not in the replica at all (never verified anything): the same answer.
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(UUID.randomUUID())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("phone_verification_required"));
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(sellerId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("own_listing"));

        String first = mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(buyerId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"promotionToken\":\"v1.promo-token-from-a-sponsored-card\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("no-store"),
                        org.hamcrest.Matchers.containsString("private"))))
                .andExpect(jsonPath("$.phone").value("+919876543210"))
                .andExpect(jsonPath("$.displayPhone").value("+91 98765 43210"))
                .andExpect(jsonPath("$.whatsappUrl").value("https://wa.me/919876543210"))
                .andExpect(jsonPath("$.seller.displayName").value("Priya S."))
                .andExpect(jsonPath("$.seller.type").value("OWNER"))
                .andExpect(jsonPath("$.address").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.revealedAt").exists())
                .andReturn().getResponse().getContentAsString();
        String revealedAt = com.jayway.jsonpath.JsonPath.read(first, "$.revealedAt");

        // Again, with or without a body: the same answer, no new lead, no quota.
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(buyerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phone").value("+919876543210"))
                .andExpect(jsonPath("$.revealedAt").value(revealedAt));
        assertThat(jdbc.queryForList("SELECT source, seeker_id, email, phone FROM leads WHERE listing_id = ?",
                listingId)).singleElement().satisfies(row -> {
                    assertThat(row.get("source")).isEqualTo("CONTACT_REVEAL");
                    assertThat(row.get("seeker_id")).isEqualTo(buyerId);
                    assertThat(row.get("email")).isNull();
                    assertThat(row.get("phone")).isEqualTo("+919812300001");
                });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM contact_reveals WHERE user_id = ?", Long.class,
                buyerId)).isEqualTo(1L);

        String leadId = jdbc.queryForObject("SELECT id::text FROM leads WHERE listing_id = ?", String.class,
                listingId);
        List<Map<String, Object>> outbox = jdbc.queryForList("""
                SELECT topic, event_type, payload::text AS payload FROM outbox_events
                WHERE payload -> 'payload' ->> 'leadId' = ?
                   OR payload -> 'payload' -> 'params' ->> 'leadId' = ?
                ORDER BY id""", leadId, leadId);
        assertThat(outbox).hasSize(5);
        assertThat(outbox.get(0)).containsEntry("topic", Topics.LEAD)
                .containsEntry("event_type", EventTypes.LEAD_CREATED);
        assertThat((String) outbox.get(0).get("payload"))
                // jsonb text: a space after each colon.
                .contains("\"source\": \"CONTACT_REVEAL\"", "\"phoneVerified\": true",
                        "\"promotionToken\": \"v1.promo-token-from-a-sponsored-card\"")
                .doesNotContain("9876543210", "9812300001");
        // The buyer's verified number is in the seller's alert (the seller is
        // told to expect a call), the seller's own number is not.
        assertSellerAlerts(outbox.subList(1, 5), "lead.contact_revealed", sellerId, "lead:" + leadId + ":revealed");
        assertThat(outbox.subList(1, 5)).allSatisfy(row -> assertThat((String) row.get("payload"))
                .contains("\"leadPhone\": \"+919812300001\"", "\"url\": \"/dashboard/leads\"")
                .doesNotContain("9876543210"));

        // The seller's CRM shows where the lead came from.
        mvc.perform(get("/api/v1/leads")
                        .header("Authorization", TestTokens.bearer(TestTokens.user(sellerId, Role.OWNER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(leadId))
                .andExpect(jsonPath("$.content[0].source").value("CONTACT_REVEAL"))
                .andExpect(jsonPath("$.content[0].phoneVerified").value(true));
        assertThat(jdbc.queryForObject("SELECT promotion_token FROM leads WHERE id = ?::uuid", String.class, leadId))
                .isEqualTo("v1.promo-token-from-a-sponsored-card");

        // An enquiry cannot pass itself off as a reveal, and is not folded into one.
        mvc.perform(post("/api/v1/properties/{id}/leads", listingId).header("Authorization", bearer(buyerId))
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Arjun","email":"arjun@example.test","phone":"+919812300001",
                                 "message":"Can I visit?","source":"contact_reveal"}"""))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForList("SELECT source FROM leads WHERE listing_id = ? ORDER BY created_at",
                String.class, listingId)).containsExactly("CONTACT_REVEAL", "ENQUIRY");

        // RENTED: gone for reveals too.
        publish(snapshot(listingId, sellerId, 2, PropertyStatus.RENTED, "2BHK in HSR Layout"));
        await().atMost(Duration.ofSeconds(60)).until(() -> "RENTED".equals(jdbc.queryForObject(
                "SELECT status FROM listing_ref WHERE id = ?", String.class, listingId)));
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(buyerId)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("listing_not_found"));

        // Neither number reaches the log.
        assertThat(output).doesNotContain("9876543210").doesNotContain("9812300001");
    }

    @Test
    void theEleventhDistinctRevealInAnHourIsRateLimitedButRepeatsStayFree() throws Exception {
        UUID agentId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        publishUser(new UserChanged(agentId, "agent@example.test", "Kiran Mehta", "9876500001", true, Role.AGENT,
                true, true, "Mehta Realty", null, null), 1);
        publishUser(new UserChanged(buyerId, "buyer@example.test", "Buyer", "+919812300009", true, Role.SEEKER,
                true, true, null, null, null), 1);
        List<UUID> listingIds = new java.util.ArrayList<>();
        for (int i = 0; i < 11; i++) {
            UUID id = UUID.randomUUID();
            listingIds.add(id);
            publish(snapshot(id, agentId, 1, PropertyStatus.ACTIVE, "Flat " + i));
        }
        awaitReplicated(listingIds.getLast(), agentId, buyerId);
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE owner_id = ?", Long.class, agentId) == 11);

        for (int i = 0; i < 10; i++) {
            mvc.perform(post(REVEAL, listingIds.get(i)).header("Authorization", bearer(buyerId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.seller.type").value("AGENT"))
                    .andExpect(jsonPath("$.seller.displayName").value("Mehta Realty"))
                    .andExpect(jsonPath("$.phone").value("+919876500001"));
        }
        String retryAfter = mvc.perform(post(REVEAL, listingIds.get(10)).header("Authorization", bearer(buyerId)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("rate_limited"))
                .andExpect(header().exists("Retry-After"))
                .andReturn().getResponse().getHeader("Retry-After");
        assertThat(Long.parseLong(retryAfter)).isBetween(1L, 3600L);
        // Already revealed: still answered.
        mvc.perform(post(REVEAL, listingIds.getFirst()).header("Authorization", bearer(buyerId)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE seeker_id = ?", Long.class, buyerId))
                .isEqualTo(10L);
    }

    @Test
    void aSellerWithoutANumberTakesEnquiriesAndAnUnknownSellerFailsClosed() throws Exception {
        UUID emailOnlySeller = UUID.randomUUID();
        UUID unknownSeller = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        publishUser(new UserChanged(emailOnlySeller, "mail@example.test", "Mail Only", null, false, Role.OWNER,
                true, true, null, null, null), 1);
        publishUser(new UserChanged(buyerId, "b2@example.test", "B", "+919812300010", true, Role.SEEKER, true,
                true, null, null, null), 1);
        publish(snapshot(first, emailOnlySeller, 1, PropertyStatus.ACTIVE, "Studio"));
        publish(snapshot(second, unknownSeller, 1, PropertyStatus.ACTIVE, "Villa"));
        awaitReplicated(first, emailOnlySeller, buyerId);
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, second) == 1);

        mvc.perform(post(REVEAL, first).header("Authorization", bearer(buyerId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("seller_enquiries_only"));

        // DEC-64 (B3-W1-1): a number the seller never verified is not shown either; enquiries still work.
        UUID unverifiedSeller = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        publishUser(new UserChanged(unverifiedSeller, "unv@example.test", "Not Verified", "+919876500064", false,
                Role.OWNER, true, true, null, null, null), 1);
        publish(snapshot(third, unverifiedSeller, 1, PropertyStatus.ACTIVE, "1BHK"));
        awaitReplicated(third, unverifiedSeller);
        mvc.perform(post(REVEAL, third).header("Authorization", bearer(buyerId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("seller_enquiries_only"))
                .andExpect(jsonPath("$.phone").doesNotExist())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("9876500064"))));
        // Verified later: the next user.updated is enough, no re-publish (another buyer, so this
        // test's buyer still ends with no leads).
        UUID laterBuyer = UUID.randomUUID();
        publishUser(new UserChanged(laterBuyer, "b3@example.test", "C", "+919812300064", true, Role.SEEKER, true,
                true, null, null, null), 1);
        publishUser(new UserChanged(unverifiedSeller, "unv@example.test", "Not Verified", "+919876500064", true,
                Role.OWNER, true, true, null, null, null), 2);
        awaitReplicated(third, laterBuyer);
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> mvc.perform(post(REVEAL, third)
                        .header("Authorization", bearer(laterBuyer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phone").value("+919876500064")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, third))
                .isEqualTo(1L);
        mvc.perform(post(REVEAL, second).header("Authorization", bearer(buyerId)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("temporarily_unavailable"));
        // A listing not replicated here, with listing-service unreachable (as in this test): fails closed.
        mvc.perform(post(REVEAL, UUID.randomUUID()).header("Authorization", bearer(buyerId)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("temporarily_unavailable"));
        // A token longer than the contract allows.
        mvc.perform(post(REVEAL, first).header("Authorization", bearer(buyerId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"promotionToken\":\"" + "x".repeat(513) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE seeker_id = ?", Long.class, buyerId))
                .isZero();
    }

    /**
     * W3-QA1-BE3-3 (DEC-108 b): the web reveals straight after the buyer verifies their phone, while the
     * user.updated event is still on its way. The replica's "not verified" is checked with identity, and a
     * "yes" waits for the replica to bring the number the lead needs. A "no", an unknown account and an
     * identity that does not answer in time all still refuse (fail closed).
     */
    @Test
    void aRevealStraightAfterVerifyingIsAnsweredOnceIdentitySaysTheNumberIsVerified() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        publishUser(new UserChanged(sellerId, "s108@example.test", "Sunita Rao", "+919876500108", true,
                Role.OWNER, true, true, null, null, null), 1);
        publishUser(new UserChanged(buyerId, "b108@example.test", "Farah", null, false, Role.SEEKER, true, true,
                null, null, null), 1);
        publish(snapshot(listingId, sellerId, 1, PropertyStatus.ACTIVE, "2BHK near the lake"));
        awaitReplicated(listingId, sellerId, buyerId);

        // The buyer has just verified: identity knows, the event reaches the replica a moment later.
        IDENTITY_PHONE_VERIFIED.put(buyerId, true);
        Thread verifiedEvent = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(400);
                publishUser(new UserChanged(buyerId, "b108@example.test", "Farah", "+919812300108", true,
                        Role.SEEKER, true, true, null, null, null), 2);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(buyerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phone").value("+919876500108"));
        verifiedEvent.join();
        assertThat(IDENTITY_ASKED).contains(buyerId).doesNotContain(sellerId);
        assertThat(jdbc.queryForList("SELECT source, phone FROM leads WHERE seeker_id = ?", buyerId))
                .singleElement().satisfies(lead -> {
                    assertThat(lead.get("source")).isEqualTo("CONTACT_REVEAL");
                    assertThat((String) lead.get("phone")).endsWith("9812300108");
                });

        // Identity says no, or does not know the account: still 403, and no lead.
        UUID unverified = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        publishUser(new UserChanged(unverified, "u108@example.test", "Una", null, false, Role.SEEKER, true, true,
                null, null, null), 1);
        awaitReplicated(listingId, unverified);
        IDENTITY_PHONE_VERIFIED.put(unverified, false);
        for (UUID seeker : List.of(unverified, unknown)) {
            mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(seeker)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("phone_verification_required"));
        }

        // Identity too slow to answer: fails closed within the timeout.
        UUID slow = UUID.randomUUID();
        IDENTITY_PHONE_VERIFIED.put(slow, true);
        IDENTITY_SLOW.add(slow);
        long started = System.nanoTime();
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(slow)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("phone_verification_required"));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1450));

        // Identity says yes but the number never reaches the replica: try again shortly, nothing counted.
        UUID lagging = UUID.randomUUID();
        publishUser(new UserChanged(lagging, "l108@example.test", "Lata", null, false, Role.SEEKER, true, true,
                null, null, null), 1);
        awaitReplicated(listingId, lagging);
        IDENTITY_PHONE_VERIFIED.put(lagging, true);
        mvc.perform(post(REVEAL, listingId).header("Authorization", bearer(lagging)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("temporarily_unavailable"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, listingId))
                .isEqualTo(1L);
    }

    /**
     * Review B1-W2-3: a deactivated seller's listing may still be live in the replica until listing-service takes it
     * down; it takes no enquiries (404, like a listing that is gone), and no lead is written.
     */
    @Test
    void aDeactivatedSellersListingTakesNoEnquiries() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        publishUser(new UserChanged(sellerId, "gone@example.test", "Gone Seller", "+919876500023", true, Role.OWNER,
                true, true, null, null, null), 1);
        publish(snapshot(listingId, sellerId, 1, PropertyStatus.ACTIVE, "2BHK in Aundh"));
        awaitReplicated(listingId, sellerId);
        String enquiry = """
                {"name":"Ravi","email":"ravi.b1w23@example.test","phone":"+919812300023","message":"Available?"}""";
        mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .contentType(MediaType.APPLICATION_JSON).content(enquiry))
                .andExpect(status().isCreated());

        // Deactivated: identity publishes the account scrubbed and disabled.
        publishUser(new UserChanged(sellerId, null, null, null, false, Role.OWNER, false, false, null, null, null),
                2);
        await().atMost(Duration.ofSeconds(60)).until(() -> !jdbc.queryForObject(
                "SELECT enabled FROM user_contacts WHERE user_id = ?", Boolean.class, sellerId));
        mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .contentType(MediaType.APPLICATION_JSON).content(enquiry.replace("23\"", "24\"")
                                .replace("b1w23", "b1w24")))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, listingId))
                .isEqualTo(1L);
    }

    /** BE3-05: lead counts for the owner's listings; a repeat enquiry is kept; budget only for new leads. */
    @Test
    void countsMatchTheInboxAndARepeatEnquiryIsKeptWithoutUsingBudget() throws Exception {
        UUID ownerId = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID someoneElses = UUID.randomUUID();
        publish(snapshot(first, ownerId, 1, PropertyStatus.ACTIVE, "2BHK in Baner"));
        publish(snapshot(second, ownerId, 1, PropertyStatus.ACTIVE, "3BHK in Aundh"));
        publish(snapshot(someoneElses, UUID.randomUUID(), 1, PropertyStatus.ACTIVE, "Villa"));
        awaitReplicated(first);
        awaitReplicated(second);
        awaitReplicated(someoneElses);

        UUID seeker = UUID.randomUUID();
        String seekerToken = bearer(seeker);
        String enquiry = """
                {"name":"Ravi","email":"ravi@example.test","phone":"+919812345005","message":"%s"}""";
        String leadId = com.jayway.jsonpath.JsonPath.read(mvc.perform(post("/api/v1/properties/{id}/leads", first)
                        .header("Authorization", seekerToken).header("Idempotency-Key", "k-1")
                        .contentType(MediaType.APPLICATION_JSON).content(enquiry.formatted("Is it available?")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.deduplicated").doesNotExist())
                .andReturn().getResponse().getContentAsString(), "$.id");
        // The same request again (same Idempotency-Key) is a replay: same lead, no budget used.
        for (int i = 0; i < 6; i++) {
            mvc.perform(post("/api/v1/properties/{id}/leads", first)
                            .header("Authorization", seekerToken).header("Idempotency-Key", "k-1")
                            .contentType(MediaType.APPLICATION_JSON).content(enquiry.formatted("Is it available?")))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.id").value(leadId));
        }
        // The seller marks it contacted; the buyer asks again: 200, kept, back to NEW.
        String ownerToken = TestTokens.bearer(TestTokens.user(ownerId, Role.OWNER));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/leads/{id}",
                        leadId).header("Authorization", ownerToken).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CONTACTED\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/properties/{id}/leads", first)
                        .header("Authorization", seekerToken)
                        .contentType(MediaType.APPLICATION_JSON).content(enquiry.formatted("Can I visit on Sunday?")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(leadId))
                .andExpect(jsonPath("$.deduplicated").value(true))
                .andExpect(jsonPath("$.status").value("NEW"));
        mvc.perform(get("/api/v1/leads/{id}/notes", leadId).header("Authorization", ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].body").value("Can I visit on Sunday?"))
                .andExpect(jsonPath("$[0].fromEnquirer").value(true));
        // DEC-108 f (W3-QA1-BE3-1): personal reads, answers and errors alike, are private and not stored.
        mvc.perform(get("/api/v1/leads").header("Authorization", ownerToken))
                .andExpect(header().stringValues("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.content[0].message").value("Is it available?"));
        // Unknown listings answer 404 however often: no budget is taken for them.
        UUID unknown = UUID.randomUUID();
        UNKNOWN_LISTINGS.add(unknown);
        for (int i = 0; i < 6; i++) {
            mvc.perform(post("/api/v1/properties/{id}/leads", unknown)
                            .header("Authorization", seekerToken)
                            .contentType(MediaType.APPLICATION_JSON).content(enquiry.formatted("Hello")))
                    .andExpect(status().isNotFound());
        }
        // New leads do take budget: 5 an hour.
        mvc.perform(post("/api/v1/properties/{id}/leads", second)
                        .header("Authorization", seekerToken)
                        .contentType(MediaType.APPLICATION_JSON).content(enquiry.formatted("And this one?")))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/v1/leads/counts").param("propertyIds", first + "," + second + "," + someoneElses)
                        .header("Authorization", ownerToken))
                .andExpect(status().isOk())
                .andExpect(header().stringValues("Cache-Control", "no-store, private"))
                .andExpect(jsonPath("$['" + first + "'].total").value(1))
                .andExpect(jsonPath("$['" + first + "'].new").value(1))
                .andExpect(jsonPath("$['" + second + "'].total").value(1))
                .andExpect(jsonPath("$['" + someoneElses + "']").doesNotExist());
        mvc.perform(get("/api/v1/properties/{id}/leads", first).header("Authorization", ownerToken))
                .andExpect(jsonPath("$.totalElements").value(1));
        String tooMany = java.util.stream.IntStream.range(0, 51).mapToObj(i -> UUID.randomUUID().toString())
                .collect(java.util.stream.Collectors.joining(","));
        mvc.perform(get("/api/v1/leads/counts").param("propertyIds", tooMany).header("Authorization", ownerToken))
                .andExpect(status().isBadRequest())
                .andExpect(header().stringValues("Cache-Control", "private, no-store"));

        // PM-SELLER-07: the CSV writes every lead phone as the web shows it, however it was stored, and a
        // spreadsheet still reads it as text (the formula guard's quote).
        jdbc.update("UPDATE leads SET phone = '9812345005' WHERE listing_id = ?", first);
        String csv = mvc.perform(get("/api/v1/leads/export.csv").header("Authorization", ownerToken))
                .andExpect(status().isOk())
                .andExpect(header().stringValues("Cache-Control", "private, no-store"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<String> rows = csv.lines().toList();
        assertThat(rows.getFirst()).contains(",phone,");
        assertThat(rows.subList(1, rows.size())).hasSize(2)
                .allSatisfy(row -> assertThat(row).contains(",'+91 98123 45005,").doesNotContain("9812345005"));
    }

    /** BE3-14 (F-16, §3.6): enquiries and reveals, newest first, with listing links; a closed listing is not live. */
    @Test
    void myEnquiriesListEnquiriesAndRevealsWithListingLinks() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID enquired = UUID.randomUUID();
        UUID revealed = UUID.randomUUID();
        publishUser(new UserChanged(sellerId, "s14@example.test", "Anita Rao", "+919876500014", true,
                Role.OWNER, true, true, null, null, null), 1);
        publishUser(new UserChanged(buyerId, null, "Dev", "+919812300014", true, Role.SEEKER, true, false,
                null, null, null), 1);
        publish(roundTwoSnapshot(enquired, sellerId, 1, PropertyStatus.ACTIVE, "nvenq014", "2-bhk-in-hsr"));
        publish(roundTwoSnapshot(revealed, sellerId, 1, PropertyStatus.ACTIVE, "nvrev014", "3-bhk-in-btm"));
        awaitReplicated(enquired, sellerId, buyerId);
        awaitReplicated(revealed);

        mvc.perform(post("/api/v1/properties/{id}/leads", enquired).header("Authorization", bearer(buyerId))
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Dev","email":"dev@example.test","phone":"+919812300014","message":"Pets ok?"}"""))
                .andExpect(status().isCreated());
        mvc.perform(post(REVEAL, revealed).header("Authorization", bearer(buyerId))).andExpect(status().isOk());
        // The enquired listing is rented out afterwards.
        publish(roundTwoSnapshot(enquired, sellerId, 2, PropertyStatus.RENTED, "nvenq014", "2-bhk-in-hsr"));
        await().atMost(Duration.ofSeconds(60)).until(() -> "RENTED".equals(jdbc.queryForObject(
                "SELECT status FROM listing_ref WHERE id = ?", String.class, enquired)));

        mvc.perform(get("/api/v1/me/enquiries").header("Authorization", bearer(buyerId)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("no-store"),
                        org.hamcrest.Matchers.containsString("private"))))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].type").value("CONTACT_REVEAL"))
                .andExpect(jsonPath("$[0].message").doesNotExist())
                .andExpect(jsonPath("$[0].revealedPhone").value("+919876500014"))
                .andExpect(jsonPath("$[0].listing.ref").value("nvrev014"))
                .andExpect(jsonPath("$[0].listing.slug").value("3-bhk-in-btm"))
                .andExpect(jsonPath("$[0].listing.live").value(true))
                .andExpect(jsonPath("$[0].listing.localityName").value("Koramangala"))
                .andExpect(jsonPath("$[0].listing.price").value(40000))
                .andExpect(jsonPath("$[1].type").value("ENQUIRY"))
                .andExpect(jsonPath("$[1].message").value("Pets ok?"))
                .andExpect(jsonPath("$[1].revealedPhone").doesNotExist())
                .andExpect(jsonPath("$[1].listing.ref").value("nvenq014"))
                .andExpect(jsonPath("$[1].listing.live").value(false));
        // The seller sees none of the buyer's list, and nobody else does either.
        mvc.perform(get("/api/v1/me/enquiries").header("Authorization", bearer(sellerId)))
                .andExpect(jsonPath("$.length()").value(0));
    }

    private static ListingSnapshot roundTwoSnapshot(UUID id, UUID owner, long version, PropertyStatus status,
            String ref, String slug) {
        Instant now = Instant.now();
        return new ListingSnapshot(id, version, owner, status, "Bright home " + ref, "Sunny and quiet.",
                com.nivas.contracts.listing.ListingType.RENT, com.nivas.contracts.listing.PropertyType.APARTMENT,
                com.nivas.contracts.listing.PossessionStatus.READY_TO_MOVE, null, null,
                com.nivas.contracts.listing.Furnishing.SEMI_FURNISHED, List.of(), (short) 2, (short) 2, (short) 1,
                (short) 3, (short) 10, (short) 5, 900, 1100, new BigDecimal("40000"), null, null, null, null, true,
                null, "bengaluru-koramangala", "Koramangala", "Bengaluru", "Karnataka", "560034", null, 12.93, 77.62,
                null, false, 0L, 1, "https://img.example/1.jpg", 70, null, now, now.plus(Duration.ofDays(60)), now,
                now, ref, slug, "bengaluru", "koramangala", com.nivas.contracts.listing.SellerType.OWNER,
                com.nivas.contracts.listing.AddressVisibility.PUBLIC,
                com.nivas.contracts.listing.ContactPreference.PHONE_AND_ENQUIRY, false);
    }

    /** BE3-15 (F-27): a private address comes with the reveal; a failed lookup fails closed and counts nothing. */
    @Test
    void aPrivateAddressComesWithTheRevealAndAFailedLookupFailsClosed() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID hidden = UUID.randomUUID();
        UUID broken = UUID.randomUUID();
        publishUser(new UserChanged(sellerId, "s15@example.test", "Meera Iyer", "+919876500015", true,
                Role.OWNER, true, true, null, null, null), 1);
        publishUser(new UserChanged(buyerId, null, "Kiran", "+919812300015", true, Role.SEEKER, true, false,
                null, null, null), 1);
        publish(snapshot(hidden, sellerId, 1, PropertyStatus.ACTIVE, "2BHK, address on request"));
        publish(snapshot(broken, sellerId, 1, PropertyStatus.ACTIVE, "3BHK"));
        awaitReplicated(hidden, sellerId, buyerId);
        awaitReplicated(broken, sellerId, buyerId);
        PRIVATE_ADDRESS.add(hidden);
        CONTACT_FAILING.add(broken);

        mvc.perform(post(REVEAL, hidden).header("Authorization", bearer(buyerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.address.line").value("14, 3rd Main, HSR Layout"))
                .andExpect(jsonPath("$.address.pincode").value("560102"));

        mvc.perform(post(REVEAL, broken).header("Authorization", bearer(buyerId)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("temporarily_unavailable"))
                .andExpect(jsonPath("$.phone").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, broken))
                .as("no lead without the lookup").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, hidden))
                .isEqualTo(1L);
    }

    /**
     * BE3-21 (F-46, UAT-240): a seller who takes enquiries only is never revealed, not even on a repeat after the
     * switch, and nothing is counted; enquiries still arrive. Other listings are unchanged.
     */
    @Test
    void anEnquiriesOnlySellerIsNotRevealedButTakesEnquiries() throws Exception {
        UUID sellerId = UUID.randomUUID();
        UUID buyerId = UUID.randomUUID();
        UUID quiet = UUID.randomUUID();
        UUID open = UUID.randomUUID();
        publishUser(new UserChanged(sellerId, "s21@example.test", "Lata Nair", "+919876500021", true,
                Role.OWNER, true, true, null, null, null), 1);
        publishUser(new UserChanged(buyerId, null, "Om", "+919812300021", true, Role.SEEKER, true, false,
                null, null, null), 1);
        publish(snapshot(quiet, sellerId, 1, PropertyStatus.ACTIVE, "2BHK in Wakad"));
        publish(snapshot(open, sellerId, 1, PropertyStatus.ACTIVE, "3BHK in Wakad"));
        awaitReplicated(quiet, sellerId, buyerId);
        awaitReplicated(open, sellerId, buyerId);

        mvc.perform(post(REVEAL, quiet).header("Authorization", bearer(buyerId))).andExpect(status().isOk());
        ENQUIRIES_ONLY.add(quiet);
        mvc.perform(post(REVEAL, quiet).header("Authorization", bearer(buyerId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("seller_enquiries_only"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("9876500021"))));
        mvc.perform(post(REVEAL, open).header("Authorization", bearer(buyerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.phone").value("+919876500021"));

        mvc.perform(post("/api/v1/properties/{id}/leads", quiet).header("Authorization", bearer(buyerId))
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Om","email":"om.21@example.test","phone":"+919812300021","message":"Visit?"}"""))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForList("SELECT source FROM leads WHERE listing_id = ? ORDER BY created_at",
                String.class, quiet)).containsExactly("CONTACT_REVEAL", "ENQUIRY");
    }

    /** BE3-09 (F-08): an enquiry's promotion token is stored and forwarded; the CRM shows each lead's kind. */
    @Test
    void anEnquiryCarriesItsPromotionTokenIntoTheLeadEvent() throws Exception {
        UUID listingId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        publish(snapshot(listingId, ownerId, 1, PropertyStatus.ACTIVE, "1BHK in Kothrud"));
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, listingId) == 1);
        String token = "v1." + "a".repeat(200) + ".sig";

        mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Meera","email":"meera@example.test","phone":"+919811100001",
                                 "promotionToken":"%s"}""".formatted("x".repeat(600))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"))
                .andExpect(jsonPath("$.errors[0].field").value("promotionToken"));

        String leadId = mvc.perform(post("/api/v1/properties/{id}/leads", listingId)
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"name":"Meera","email":"meera@example.test","phone":"+919811100001",
                                 "message":"Pets allowed?","promotionToken":"%s"}""".formatted(token)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"id\"\\s*:\\s*\"([^\"]+)\".*", "$1");

        String event = jdbc.queryForObject("""
                SELECT payload::text FROM outbox_events
                 WHERE event_type = ? AND payload -> 'payload' ->> 'leadId' = ?""", String.class,
                EventTypes.LEAD_CREATED, leadId);
        assertThat(event).contains("\"promotionToken\": \"" + token + "\"", "\"source\": \"ENQUIRY\"",
                "\"phoneVerified\": false");

        mvc.perform(get("/api/v1/leads")
                        .header("Authorization", TestTokens.bearer(TestTokens.user(ownerId, Role.OWNER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(leadId))
                .andExpect(jsonPath("$.content[0].source").value("ENQUIRY"))
                .andExpect(jsonPath("$.content[0].phoneVerified").value(false));
    }

    private static final String REVEAL = "/api/v1/properties/{id}/contact-reveal";

    private static String bearer(UUID userId) {
        return TestTokens.bearer(TestTokens.user(userId, Role.SEEKER));
    }

    private void publishUser(UserChanged user, long version) throws Exception {
        EventEnvelope envelope = codec.envelope(EventTypes.USER_UPDATED, user.userId().toString(), version, user);
        kafka.send(Topics.USER, user.userId().toString(), codec.write(envelope)).get();
    }

    private void awaitReplicated(UUID listingId, UUID... userIds) {
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM listing_ref WHERE id = ?", Long.class, listingId) == 1
                && java.util.Arrays.stream(userIds).allMatch(id -> jdbc.queryForObject(
                        "SELECT count(*) FROM user_contacts WHERE user_id = ?", Long.class, id) == 1));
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

    /** One {@code notification.requested} per seller channel, each with its own dedupe key. */
    private static void assertSellerAlerts(List<Map<String, Object>> rows, String template, UUID sellerId,
            String key) {
        assertThat(rows).hasSize(4).allSatisfy(row -> {
            assertThat(row).containsEntry("topic", Topics.NOTIFICATION)
                    .containsEntry("event_type", EventTypes.NOTIFICATION_REQUESTED);
            assertThat((String) row.get("payload")).contains("\"template\": \"" + template + "\"",
                    "\"recipientId\": \"" + sellerId + "\"");
        });
        assertThat(rows).extracting(row -> (String) row.get("payload")).satisfiesExactly(
                inApp -> assertThat(inApp).contains("\"channel\": \"IN_APP\"", "\"dedupeKey\": \"" + key + "\""),
                email -> assertThat(email).contains("\"channel\": \"EMAIL\"",
                        "\"dedupeKey\": \"" + key + ":email\""),
                sms -> assertThat(sms).contains("\"channel\": \"SMS\"", "\"dedupeKey\": \"" + key + ":sms\""),
                whatsApp -> assertThat(whatsApp).contains("\"channel\": \"WHATSAPP\"",
                        "\"dedupeKey\": \"" + key + ":whatsapp\""));
    }

}
