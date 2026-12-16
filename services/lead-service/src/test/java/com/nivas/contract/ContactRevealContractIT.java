package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.opentest4j.TestAbortedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for the contact reveal (backlog §3.5, DEC-01; BE3-03 with BE3-15 for the internal contact
 * lookup and private addresses; QA1-E, written red first).
 *
 * <p>The seller and seeker arrive as {@link UserChanged} events and the listing as a {@link ListingSnapshot},
 * the way they do in production. listing-service's internal contact endpoint (§3.13) is an in-process HTTP
 * stand-in, so the fail-closed rule can be tested by making it fail.
 */
@RequiresDocker
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.config.import=classpath:nivas-test.yml")
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ExtendWith(ContactRevealContractIT.Pending.class)
@ContextConfiguration(initializers = ContactRevealContractIT.StandIns.class)
class ContactRevealContractIT {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final String SELLER_PHONE = "+919800012345";
    static final ListingStub LISTING = ListingStub.start();

    /**
     * Points lead-service at the listing stand-in. {@link LeadCountsContractIT} uses the same initializer and
     * annotations, so both share one application context (and its containers); the stand-in therefore stays up
     * for the whole JVM rather than being stopped after this class.
     */
    static final class StandIns implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            TestPropertyValues.of("nivas.services.listing=" + LISTING.url(),
                    "nivas.client.token-uri=" + LISTING.url() + "/oauth2/token").applyTo(context);
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    JdbcTemplate jdbc;

    RestClient http;
    UUID seller;
    UUID seeker;
    UUID unverified;
    UUID listing;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        seller = UUID.randomUUID();
        seeker = UUID.randomUUID();
        unverified = UUID.randomUUID();
        user(seller, "Priya Sharma", SELLER_PHONE, true, Role.OWNER);
        user(seeker, "Arjun Rao", "+919811122233", true, Role.SEEKER);
        user(unverified, "Meera Iyer", "+919822233344", false, Role.SEEKER);
        listing = UUID.randomUUID();
        publishListing(listing, seller, PropertyStatus.ACTIVE, AddressVisibility.PUBLIC);
        awaitReplica(listing, "ACTIVE");
    }

    /** UAT-011: anonymous callers are asked to sign in. */
    @Test
    void anonymousIs401() {
        assertProblem(reveal(listing, null), 401, "unauthenticated");
    }

    /** UAT-011, DEC-01: a signed-in user without a verified phone must verify first. */
    @Test
    void unverifiedPhoneIs403() {
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(listing, unverified),
                x -> x.getStatusCode().value() != 404);
        assertProblem(r, 403, "phone_verification_required");
    }

    /** UAT-011, UAT-194: a verified user sees the seller's phone once; the reveal is a lead; repeats are free. */
    @Test
    void verifiedUserSeesThePhoneAndTheSellerGetsALead() {
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(listing, seeker),
                x -> x.getStatusCode().value() == 200);
        JsonNode b = JSON.readTree(r.getBody());
        assertThat(b.get("phone").asString()).isEqualTo(SELLER_PHONE);
        assertThat(b.get("displayPhone").asString()).isEqualTo("+91 98000 12345");
        assertThat(b.get("whatsappUrl").asString()).isEqualTo("https://wa.me/919800012345");
        assertThat(b.get("seller").get("displayName").asString()).isEqualTo("Priya S.");
        assertThat(b.get("seller").get("type").asString()).isEqualTo("OWNER");
        assertThat(b.get("address").isNull()).as("public address is not repeated").isTrue();
        assertThat(Instant.parse(b.get("revealedAt").asString())).isBefore(Instant.now().plusSeconds(5));
        assertThat(r.getHeaders().getCacheControl()).contains("private", "no-store");

        ResponseEntity<String> again = reveal(listing, seeker);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, listing))
                .as("a repeat reveal creates no second lead").isEqualTo(1L);

        String crm = http.get().uri("/api/v1/leads").header("Authorization", bearer(seller, Role.OWNER))
                .retrieve().body(String.class);
        assertThat(crm).contains("CONTACT_REVEAL").contains(listing.toString());
    }

    /** §3.5: the seller cannot reveal their own listing. */
    @Test
    void ownListingIs409() {
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(listing, seller),
                x -> x.getStatusCode().value() != 403);
        assertProblem(r, 409, "own_listing");
    }

    /** UAT-011: unknown and no-longer-live listings are not found. */
    @Test
    void notLiveIs404() {
        assertProblem(reveal(UUID.randomUUID(), seeker), 404, "listing_not_found");
        UUID rented = UUID.randomUUID();
        publishListing(rented, seller, PropertyStatus.RENTED, AddressVisibility.PUBLIC);
        awaitReplica(rented, "RENTED");
        assertProblem(reveal(rented, seeker), 404, "listing_not_found");
    }

    /**
     * DEC-64 (final; review B3-W1-1, UAT-239): a seller whose phone was never OTP-verified is enquiries-only. The
     * reveal is 403 seller_enquiries_only, with no number and no address, and no lead or quota is spent. Every
     * successful reveal in this class is of {@code seller}, whose phone is verified.
     */
    @Test
    void aSellerWithAnUnverifiedPhoneIsEnquiriesOnly() {
        UUID typed = UUID.randomUUID();
        user(typed, "Kiran Das", "+919833344455", false, Role.OWNER);
        UUID theirs = UUID.randomUUID();
        publishListing(theirs, typed, PropertyStatus.ACTIVE, AddressVisibility.PUBLIC);
        awaitReplica(theirs, "ACTIVE");
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(theirs, seeker),
                x -> x.getStatusCode().value() != 404 && x.getStatusCode().value() != 503);
        assertThat(r.getBody()).doesNotContain("98333").doesNotContain("44455").doesNotContain("5th Cross");
        assertProblem(r, 403, "seller_enquiries_only");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, theirs))
                .as("no lead for a refused reveal").isZero();
    }

    /** F-27 (BE3-15): a private address is shared only through the reveal. */
    @Test
    void privateAddressComesWithTheReveal() {
        UUID hidden = UUID.randomUUID();
        publishListing(hidden, seller, PropertyStatus.ACTIVE, AddressVisibility.PRIVATE);
        awaitReplica(hidden, "ACTIVE");
        LISTING.contacts.put(hidden, contact(hidden, "PRIVATE"));
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(hidden, seeker),
                x -> x.getStatusCode().value() == 200);
        JsonNode address = JSON.readTree(r.getBody()).get("address");
        assertThat(address.get("line").asString()).isEqualTo("188, 5th Cross");
        assertThat(address.get("pincode").asString()).isEqualTo("560034");
    }

    /** BE3-15: when the internal contact lookup fails the reveal fails closed. */
    @Test
    void failsClosedWhenTheContactLookupFails() {
        UUID broken = UUID.randomUUID();
        publishListing(broken, seller, PropertyStatus.ACTIVE, AddressVisibility.PUBLIC);
        awaitReplica(broken, "ACTIVE");
        LISTING.failing.add(broken);
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(broken, seeker),
                x -> x.getStatusCode().value() != 403);
        assertProblem(r, 503, "temporarily_unavailable");
        assertThat(r.getBody()).doesNotContain("98000");
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> reveal(UUID id, UUID user) {
        var spec = http.post().uri("/api/v1/properties/{id}/contact-reveal", id).body(Map.of());
        if (user != null) {
            spec.header("Authorization", bearer(user, user.equals(seller) ? Role.OWNER : Role.SEEKER));
        }
        return spec.retrieve().toEntity(String.class);
    }

    private static String bearer(UUID user, Role role) {
        return TestTokens.bearer(TestTokens.user(user, role));
    }

    /** DEC-64 (B3-W1-1): a seller number that was never OTP-verified is not shown; nothing is counted. */
    @Test
    void anUnverifiedSellerNumberIsNotShown() {
        UUID unverifiedSeller = UUID.randomUUID();
        user(unverifiedSeller, "Ravi Kumar", "+919833344455", false, Role.OWNER);
        UUID theirs = UUID.randomUUID();
        publishListing(theirs, unverifiedSeller, PropertyStatus.ACTIVE, AddressVisibility.PRIVATE);
        awaitReplica(theirs, "ACTIVE");
        LISTING.contacts.put(theirs, contact(theirs, "PRIVATE"));
        // Until both users are replicated the answer is 503 or phone_verification_required.
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(() -> reveal(theirs, seeker),
                x -> x.getStatusCode().value() == 403 && x.getBody().contains("seller_enquiries_only"));
        assertProblem(r, 403, "seller_enquiries_only");
        assertThat(r.getBody()).doesNotContain("9833344455").doesNotContain("5th Cross");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM leads WHERE listing_id = ?", Long.class, theirs))
                .isZero();
    }

    static void assertProblem(ResponseEntity<String> r, int status, String code) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
        assertThat(JSON.readTree(r.getBody()).path("code").asString("")).as(r.getBody()).isEqualTo(code);
    }

    private void user(UUID id, String name, String phone, boolean phoneVerified, Role role) {
        var u = new UserChanged(id, "user." + id + "@example.test", name, phone, phoneVerified, role, true, true,
                null, null, null);
        kafka.send(Topics.USER, id.toString(), codec.write(codec.envelope(EventTypes.USER_UPDATED, id.toString(), 1, u)))
                .join();
    }

    private void publishListing(UUID id, UUID owner, PropertyStatus status, AddressVisibility visibility) {
        LISTING.contacts.put(id, contact(id, visibility.name()));
        Instant now = Instant.now();
        var s = new ListingSnapshot(id, 1, owner, status, "Bright 2 BHK near the metro", "Sunny and quiet.",
                ListingType.RENT, PropertyType.APARTMENT, PossessionStatus.READY_TO_MOVE, null, null,
                Furnishing.SEMI_FURNISHED, List.of(), (short) 2, (short) 2, (short) 1, (short) 3, (short) 10,
                (short) 5, 900, 1100, new BigDecimal("40000"), null, null, null, null, true, null,
                "bengaluru-koramangala", "Koramangala", "Bengaluru", "Karnataka", "560034", "188, 5th Cross",
                12.9352, 77.6245, null, false, 0L, 1, "https://img.example/1.jpg", 70, null,
                status == PropertyStatus.ACTIVE ? now : null, now.plus(Duration.ofDays(60)), now, now,
                "k7m2x9qa", "2-bhk-apartment-for-rent-in-koramangala-bengaluru", "bengaluru", "koramangala",
                SellerType.OWNER, visibility, ContactPreference.PHONE_AND_ENQUIRY, false);
        kafka.send(Topics.LISTING, id.toString(),
                codec.write(codec.envelope(EventTypes.LISTING_CHANGED, id.toString(), 1, s))).join();
    }

    private String contact(UUID id, String visibility) {
        UUID owner = seller;
        return "{\"ownerId\":\"" + owner + "\",\"status\":\"ACTIVE\",\"contactPreference\":\"PHONE_AND_ENQUIRY\","
                + "\"addressVisibility\":\"" + visibility + "\",\"addressLine\":\"188, 5th Cross\",\"pincode\":\"560034\"}";
    }

    private void awaitReplica(UUID id, String status) {
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForList(
                "SELECT status FROM listing_ref WHERE id = ?", String.class, id).contains(status));
    }

    /** listing-service stand-in: {@code /internal/listings/{id}/contact} and a service token. */
    static final class ListingStub {
        final HttpServer server;
        final Map<UUID, String> contacts = new ConcurrentHashMap<>();
        final java.util.Set<UUID> failing = ConcurrentHashMap.newKeySet();

        private ListingStub(HttpServer server) {
            this.server = server;
        }

        static ListingStub start() {
            try {
                HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                ListingStub stub = new ListingStub(s);
                s.createContext("/", stub::handle);
                s.start();
                return stub;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            int status = 200;
            String json;
            var m = java.util.regex.Pattern.compile("^/internal/listings/([0-9a-f-]{36})/contact$").matcher(path);
            if (path.equals("/oauth2/token")) {
                json = "{\"access_token\":\"" + TestTokens.service("lead-service")
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
            } else if (m.matches()) {
                UUID id = UUID.fromString(m.group(1));
                if (failing.contains(id)) {
                    status = 500;
                    json = "{\"code\":\"internal_error\"}";
                } else {
                    json = contacts.get(id);
                    if (json == null) {
                        status = 404;
                        json = "{\"code\":\"listing_not_found\"}";
                    }
                }
            } else {
                status = 404;
                json = "{}";
            }
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        }
    }

    /** Red-first contract tests (QA1-E, DEC-33): see scripts/contract/it-pending.properties. */
    static final class Pending implements InvocationInterceptor {

        private static final Properties LIST = load();
        private static final boolean STRICT = Boolean.parseBoolean(System.getProperty("nivas.pending.strict",
                String.valueOf(System.getenv("NIVAS_PENDING_STRICT"))));

        @Override
        public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            String id = context.getRequiredTestClass().getSimpleName() + "." + context.getRequiredTestMethod().getName();
            String ticket = waitingOn(id);
            if (ticket == null) {
                invocation.proceed();
                return;
            }
            try {
                invocation.proceed();
            } catch (TestAbortedException e) {
                throw e;
            } catch (AssertionError | RuntimeException e) {
                if (STRICT) {
                    throw e;
                }
                String why = String.valueOf(e.getMessage()).replaceAll("\\s+", " ");
                throw new TestAbortedException("PENDING " + id + " waiting on " + ticket + ": "
                        + why.substring(0, Math.min(400, why.length())), e);
            }
            String fixed = "FIXED " + id + " passes but is listed as waiting on " + ticket
                    + ": delete its line in scripts/contract/it-pending.properties";
            if (STRICT) {
                throw new AssertionError(fixed);
            }
            System.out.println(fixed);
        }

        static String waitingOn(String id) {
            String best = null;
            for (String key : LIST.stringPropertyNames()) {
                boolean match = key.equals(id) || (key.endsWith("*") && id.startsWith(key.substring(0, key.length() - 1)));
                if (match && (best == null || key.length() > best.length())) {
                    best = key;
                }
            }
            return best == null ? null : LIST.getProperty(best);
        }

        private static Properties load() {
            Properties p = new Properties();
            for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
                Path file = dir.resolve("scripts/contract/it-pending.properties");
                if (Files.isRegularFile(file)) {
                    try (var in = Files.newBufferedReader(file)) {
                        p.load(in);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    break;
                }
            }
            return p;
        }
    }
}
