package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.Amenity;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for organic search, home and sitemap buckets (backlog §3.4; QA1-E, written red first).
 *
 * <p>Pairs with BE2-01 (summary identity fields, slug-or-name city, seller type, locality facet), BE2-02 (error
 * codes, cache headers, unknown city) and BE2-03 (sitemap buckets). Listings arrive the way they do in production,
 * as {@link ListingSnapshot} events, each test in its own made-up city.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "nivas.rate-limit.search.permits=100000")
@Import({ Containers.Elasticsearch.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(SearchContractIT.Pending.class)
@ContextConfiguration(initializers = PromotedServeContractIT.StandIns.class)
class SearchContractIT {

    static final Pattern PHONE = Pattern.compile("(\\+?91[\\s-]?)?[6-9]\\d{4}[\\s-]?\\d{5}(?!\\d)");
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    String city;
    String citySlug;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        long n = Math.abs(UUID.randomUUID().getLeastSignificantBits() % 1_000_000);
        citySlug = "qaville" + n;
        city = "Qaville" + n;
        PromotedServeContractIT.MONETIZATION.city(citySlug, city);
    }

    /** UAT-011, §3.4: every card carries ref, slug and place slugs, and never contact data or a private address. */
    @Test
    void summariesCarryIdentityAndNoContactData() {
        UUID id = UUID.randomUUID();
        publish(Listing.of(id, city, citySlug).address(AddressVisibility.PRIVATE).build());
        JsonNode card = awaitCards("city=" + citySlug, 1).get(0);
        assertThat(card.get("id").asString()).isEqualTo(id.toString());
        assertThat(card.get("ref").asString()).isEqualTo(Listing.ref(id));
        assertThat(card.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-koramangala-" + citySlug);
        assertThat(card.get("citySlug").asString()).isEqualTo(citySlug);
        assertThat(card.get("city").asString()).isEqualTo(city);
        assertThat(card.get("localitySlug").asString()).isEqualTo(citySlug + "-koramangala");
        assertThat(card.get("localityUrlSlug").asString()).isEqualTo("koramangala");
        assertThat(card.get("sellerType").asString()).isEqualTo("OWNER");
        assertThat(card.get("price").isNumber()).as("price is a plain number").isTrue();
        assertThat(card.get("verified").asBoolean()).isFalse();
        String raw = card.toString();
        assertThat(PHONE.matcher(raw).find()).as("phone in %s", raw).isFalse();
        assertThat(raw).doesNotContain("188, 5th Cross").doesNotContain("@");
    }

    /** §3.4: `city` accepts the slug or the name; `sellerType` filters; the locality facet carries its URL slug. */
    @Test
    void cityBySlugOrNameSellerTypeAndLocalityFacet() {
        UUID owner = UUID.randomUUID();
        UUID agent = UUID.randomUUID();
        publish(Listing.of(owner, city, citySlug).build());
        publish(Listing.of(agent, city, citySlug).seller(SellerType.AGENT).build());
        awaitCards("city=" + city, 2);
        assertThat(ids(cards("city=" + citySlug))).containsExactlyInAnyOrder(owner.toString(), agent.toString());
        assertThat(ids(cards("city=" + citySlug + "&sellerType=AGENT"))).containsExactly(agent.toString());
        assertThat(ids(cards("city=" + citySlug + "&sellerType=OWNER"))).containsExactly(owner.toString());

        JsonNode localities = search("city=" + citySlug).get("facets").get("localities");
        assertThat(localities).as("facets.localities").isNotNull();
        JsonNode bucket = localities.get(0);
        assertThat(bucket.get("key").asString()).isEqualTo(citySlug + "-koramangala");
        assertThat(bucket.get("urlSlug").asString()).isEqualTo("koramangala");
        assertThat(bucket.get("label").asString()).isEqualTo("Koramangala");
        assertThat(bucket.get("count").asInt()).isEqualTo(2);
    }

    /** UAT-124: impossible queries are the caller's mistake, with a code the web can branch on. */
    @Test
    void badQueriesHaveCodes() {
        assertProblem(get("/api/v1/search?minPrice=50000&maxPrice=10000", null), 400, "invalid_parameter");
        assertProblem(get("/api/v1/search?bedrooms=-1", null), 400, "invalid_parameter");
        assertProblem(get("/api/v1/search?page=500&size=100", null), 400, "result_window_exceeded");
    }

    /**
     * W3-QA1-BE2-1, §3.0.1: field errors are {field, code, message}, and the web branches on code, so every
     * field error a search 400 names carries one. These are the requests the live contract and UAT-159 make.
     */
    @Test
    void fieldErrorsCarryACode() {
        Map<String, String> fieldByRequest = new LinkedHashMap<>();
        fieldByRequest.put("/api/v1/search?city=" + citySlug + "&minPrice=50000&maxPrice=10000", "minPrice");
        fieldByRequest.put("/api/v1/search/promoted?surfaces=SIMILAR_RAIL,SEARCH_TOP&forListing=" + UUID.randomUUID(),
                "surfaces");
        fieldByRequest.put("/api/v1/search/promoted?surfaces=SEARCH_TOP&listingType=RENT&city=" + citySlug
                + "&furnishing=FURNISHED", "furnishing");
        fieldByRequest.forEach((request, field) -> {
            ResponseEntity<String> r = get(request, null);
            assertProblem(r, 400, "invalid_parameter");
            JsonNode first = JSON.readTree(r.getBody()).path("errors").path(0);
            assertThat(first.path("field").asString("")).as(r.getBody()).isEqualTo(field);
            assertThat(first.path("code").asString("")).as(r.getBody()).isEqualTo("invalid_parameter");
            assertThat(first.path("message").asString("")).as(r.getBody()).isNotBlank();
        });
    }

    /** §3.0.1, §3.4: anonymous search is publicly cacheable, signed-in search is private. */
    @Test
    void searchCacheHeaders() {
        ResponseEntity<String> anon = get("/api/v1/search?city=" + citySlug, null);
        assertThat(anon.getStatusCode().value()).isEqualTo(200);
        assertThat(anon.getHeaders().getCacheControl()).contains("public", "max-age=30");
        String token = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.SEEKER));
        ResponseEntity<String> signedIn = get("/api/v1/search?city=" + citySlug, token);
        assertThat(signedIn.getHeaders().getCacheControl()).contains("private", "no-store");
    }

    /**
     * UAT-120: the city home page answers 404 for anything that is not an active city, by slug or name in any case;
     * home pages are cacheable. Cities come from listing-service's directory (the stand-in, review Q1-W1-1).
     */
    @Test
    void homePagesAndUnknownCities() {
        assertProblem(get("/api/v1/home/atlantis-under-the-sea", null), 404, "city_not_found");
        ResponseEntity<String> home = get("/api/v1/home", null);
        assertThat(home.getStatusCode().value()).isEqualTo(200);
        assertThat(home.getHeaders().getCacheControl()).contains("public", "max-age=60", "s-maxage=300");
        for (String spelling : List.of(citySlug, city, citySlug.toUpperCase())) {
            ResponseEntity<String> cityHome = get("/api/v1/home/" + spelling, null);
            assertThat(cityHome.getStatusCode().value()).as("%s: %s", spelling, cityHome.getBody()).isEqualTo(200);
            assertThat(JSON.readTree(cityHome.getBody()).get("city").get("slug").asString()).isEqualTo(citySlug);
            assertThat(cityHome.getHeaders().getCacheControl()).contains("public", "max-age=60", "s-maxage=300");
        }
    }

    /**
     * W3-QA1-BE2-3, §3.0.1 (smoke.cache.home): home pages carry a strong ETag and a Last-Modified, and a matching
     * If-None-Match gets 304 with no body and the same cache headers.
     */
    @Test
    void homePagesRevalidate() {
        for (String path : List.of("/api/v1/home", "/api/v1/home/" + citySlug)) {
            ResponseEntity<String> first = get(path, null);
            assertThat(first.getStatusCode().value()).as("%s: %s", path, first.getBody()).isEqualTo(200);
            String etag = first.getHeaders().getETag();
            assertThat(etag).as(path).isNotBlank().startsWith("\"").endsWith("\"");
            assertThat(first.getHeaders().getLastModified()).as(path).isPositive();
            ResponseEntity<String> again = get(path, null);
            assertThat(again.getHeaders().getETag()).as(path).isEqualTo(etag);
            assertThat(again.getBody()).as(path).isEqualTo(first.getBody());

            ResponseEntity<String> notModified = http.get().uri(path).header(HttpHeaders.IF_NONE_MATCH, etag)
                    .retrieve().toEntity(String.class);
            assertThat(notModified.getStatusCode().value()).as(path).isEqualTo(304);
            assertThat(notModified.getBody()).as(path).isNull();
            assertThat(notModified.getHeaders().getETag()).as(path).isEqualTo(etag);
            assertThat(notModified.getHeaders().getCacheControl()).as(path)
                    .contains("public", "max-age=60", "s-maxage=300");

            ResponseEntity<String> stale = http.get().uri(path).header(HttpHeaders.IF_NONE_MATCH, "\"home-stale\"")
                    .retrieve().toEntity(String.class);
            assertThat(stale.getStatusCode().value()).as(path).isEqualTo(200);
            assertThat(stale.getBody()).as(path).isEqualTo(first.getBody());
        }
    }

    /** UAT-111: sitemap buckets group live listings by facet, with counts and the cheapest price. */
    @Test
    void sitemapBucketsGroupLiveListings() {
        publish(Listing.of(UUID.randomUUID(), city, citySlug).price(42000).build());
        publish(Listing.of(UUID.randomUUID(), city, citySlug).price(45000).build());
        publish(Listing.of(UUID.randomUUID(), city, citySlug).status(PropertyStatus.ARCHIVED).price(1000).build());
        awaitCards("city=" + citySlug, 2);
        JsonNode bucket = await().atMost(TIMEOUT).until(this::findBucket, b -> b != null);
        assertThat(bucket.get("listingType").asString()).isEqualTo("RENT");
        assertThat(bucket.get("propertyType").asString()).isEqualTo("APARTMENT");
        assertThat(bucket.get("bedrooms").asInt()).isEqualTo(2);
        assertThat(bucket.get("sellerType").asString()).isEqualTo("OWNER");
        assertThat(bucket.get("localityUrlSlug").asString()).isEqualTo("koramangala");
        assertThat(bucket.get("count").asInt()).isEqualTo(2);
        assertThat(bucket.get("minPrice").asInt()).isEqualTo(42000);
        assertThat(get("/api/v1/seo/sitemap/buckets", null).getHeaders().getCacheControl())
                .contains("public", "max-age=900");
    }

    // ------------------------------------------------------------------------------------------ helpers

    private JsonNode findBucket() {
        String after = null;
        for (int page = 0; page < 50; page++) {
            ResponseEntity<String> r = get("/api/v1/seo/sitemap/buckets" + (after == null ? "" : "?after=" + after), null);
            if (r.getStatusCode().value() != 200) {
                throw new AssertionError("buckets: " + r.getStatusCode() + " " + r.getBody());
            }
            JsonNode b = JSON.readTree(r.getBody());
            for (JsonNode bucket : b.get("buckets")) {
                if (citySlug.equals(bucket.path("citySlug").asString(""))
                        && (citySlug + "-koramangala").equals(bucket.path("localitySlug").asString(""))) {
                    return bucket;
                }
            }
            if (!b.hasNonNull("after")) {
                return null;
            }
            after = b.get("after").asString();
        }
        return null;
    }

    ResponseEntity<String> get(String path, String bearer) {
        var spec = http.get().uri(path);
        if (bearer != null) {
            spec.header("Authorization", bearer);
        }
        return spec.retrieve().toEntity(String.class);
    }

    private JsonNode search(String query) {
        ResponseEntity<String> r = get("/api/v1/search?" + query, null);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return JSON.readTree(r.getBody());
    }

    private List<JsonNode> cards(String query) {
        List<JsonNode> out = new ArrayList<>();
        search(query).get("results").get("content").forEach(out::add);
        return out;
    }

    private List<JsonNode> awaitCards(String query, int count) {
        return await().atMost(TIMEOUT).until(() -> cards(query), c -> c.size() == count);
    }

    private static List<String> ids(List<JsonNode> cards) {
        return cards.stream().map(c -> c.get("id").asString()).toList();
    }

    static void assertProblem(ResponseEntity<String> r, int status, String code) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
        assertThat(JSON.readTree(r.getBody()).path("code").asString("")).as(r.getBody()).isEqualTo(code);
        JsonNode errors = JSON.readTree(r.getBody()).path("errors");
        for (int i = 0; i < errors.size(); i++) {
            assertThat(errors.get(i).path("code").asString("")).as("§3.0.1 errors[%d].code: %s", i, r.getBody())
                    .isNotBlank();
        }
    }

    void publish(ListingSnapshot s) {
        var envelope = codec.envelope(EventTypes.LISTING_CHANGED, s.id().toString(), s.version(), s);
        kafka.send(Topics.LISTING, s.id().toString(), codec.write(envelope)).join();
    }

    /** A round-2 {@link ListingSnapshot} (every new field filled) with sensible defaults. */
    static final class Listing {
        UUID id;
        UUID owner = UUID.randomUUID();
        long version = 1;
        PropertyStatus status = PropertyStatus.ACTIVE;
        String city;
        String citySlug;
        PropertyType type = PropertyType.APARTMENT;
        ListingType listingType = ListingType.RENT;
        short bedrooms = 2;
        int price = 40000;
        SellerType seller = SellerType.OWNER;
        AddressVisibility address = AddressVisibility.PUBLIC;
        boolean conquestOptOut;

        static Listing of(UUID id, String city, String citySlug) {
            Listing l = new Listing();
            l.id = id;
            l.city = city;
            l.citySlug = citySlug;
            return l;
        }

        /** A valid ref derived from the id (32-character Crockford-style alphabet, 8 characters). */
        static String ref(UUID id) {
            String alphabet = "0123456789abcdefghjkmnpqrstvwxyz";
            long bits = id.getMostSignificantBits();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(alphabet.charAt((int) (bits & 31)));
                bits >>>= 5;
            }
            return sb.toString();
        }

        Listing owner(UUID owner) { this.owner = owner; return this; }
        Listing status(PropertyStatus status) { this.status = status; return this; }
        Listing price(int price) { this.price = price; return this; }
        Listing bedrooms(int bedrooms) { this.bedrooms = (short) bedrooms; return this; }
        Listing type(PropertyType type) { this.type = type; return this; }
        Listing seller(SellerType seller) { this.seller = seller; return this; }
        Listing address(AddressVisibility address) { this.address = address; return this; }
        Listing conquestOptOut() { this.conquestOptOut = true; return this; }
        Listing version(long version) { this.version = version; return this; }

        ListingSnapshot build() {
            Instant now = Instant.now();
            String slug = bedrooms + "-bhk-" + type.name().toLowerCase().replace('_', '-') + "-for-"
                    + listingType.name().toLowerCase() + "-in-koramangala-" + citySlug;
            return new ListingSnapshot(id, version, owner, status,
                    "Bright " + bedrooms + " BHK in " + city, "Sunny, quiet, close to the metro.", listingType,
                    type, PossessionStatus.READY_TO_MOVE, null, null, Furnishing.SEMI_FURNISHED,
                    List.of(Amenity.LIFT, Amenity.PARKING),
                    bedrooms, (short) 2, (short) 1, (short) 3, (short) 10, (short) 5, 900, 1100,
                    new BigDecimal(price), new BigDecimal("44.44"), BigDecimal.ZERO, null, null, true,
                    UUID.nameUUIDFromBytes((citySlug + "-koramangala").getBytes()), citySlug + "-koramangala",
                    "Koramangala", city, "Karnataka", "560034", "188, 5th Cross", 12.9352, 77.6245,
                    null, false, 0L, 3, "https://img.example/1.jpg", 70,
                    null, status == PropertyStatus.ACTIVE ? now : null, now.plus(Duration.ofDays(60)), now, now,
                    ref(id), slug, citySlug, "koramangala", seller, address, ContactPreference.PHONE_AND_ENQUIRY,
                    conquestOptOut);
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
            // DEC-75 (a): a listed test that passes fails the build, strict or not, until its line is deleted
            throw new AssertionError("FIXED " + id + " passes but is listed as waiting on " + ticket
                    + ": delete its line in scripts/contract/it-pending.properties");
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
