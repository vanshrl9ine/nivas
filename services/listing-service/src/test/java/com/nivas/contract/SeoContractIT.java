package com.nivas.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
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
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Launch contract for the SEO reads of listing-service (backlog §3.2, §3.3; QA1-E, written red first).
 *
 * <p>Pairs with BE1-02 (ref and computed slug), BE1-04 (SEO detail and resolver: 404 vs 410, ETag, 304),
 * BE1-05 (public detail without contact data) and BE1-06 (sitemap feed). Until those merge, the tests are
 * listed in {@code scripts/contract/it-pending.properties} and report PENDING instead of failing.
 * Everything is driven through the public API, as the website drives it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(SeoContractIT.Pending.class)
class SeoContractIT {

    /** Any Indian mobile, plain or written with spaces or hyphens (review Q1-W0-1). */
    static final Pattern PHONE = Pattern.compile("(\\+?91[\\s-]?)?[6-9]\\d{4}[\\s-]?\\d{5}(?!\\d)");
    static final Pattern REF = Pattern.compile("^[0-9abcdefghjkmnpqrstvwxyz]{8}$");
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID owner;
    String ownerToken;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        owner = UUID.randomUUID();
        ownerToken = TestTokens.bearer(TestTokens.user(owner, Role.OWNER));
        var user = new UserChanged(owner, "priya." + owner + "@example.test", "Priya Sharma", "+919800012345", true,
                Role.OWNER, true, true, null, null, null);
        var envelope = codec.envelope(EventTypes.USER_UPDATED, owner.toString(), 1, user);
        kafka.send(Topics.USER, owner.toString(), codec.write(envelope)).join();
    }

    /** UAT-117, UAT-122: a live listing's SEO detail by ref, with every §3.2 field and conditional GET. */
    @Test
    void seoDetailOfALiveListing() {
        UUID id = createAndPublish();
        String ref = refOf(id);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            ResponseEntity<String> r = get("/api/v1/seo/listings/" + ref, Map.of());
            assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
            JsonNode b = JSON.readTree(r.getBody());
            assertThat(b.get("id").asString()).isEqualTo(id.toString());
            assertThat(b.get("ref").asString()).isEqualTo(ref);
            assertThat(b.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-bengaluru");
            assertThat(b.get("status").asString()).isEqualTo("ACTIVE");
            assertThat(b.get("city").get("slug").asString()).isEqualTo("bengaluru");
            assertThat(b.get("seller").get("type").asString()).isEqualTo("OWNER");
            assertThat(b.get("seller").get("displayName").asString()).isEqualTo("Priya S.");
            for (String field : List.of("title", "price", "listingType", "propertyType", "images", "addressVisibility",
                    "contactPreference", "publishedAt", "updatedAt")) {
                assertThat(b.has(field)).as("field %s", field).isTrue();
            }
            assertNoContactData(r.getBody());
            assertThat(r.getHeaders().getCacheControl())
                    .contains("public", "max-age=60", "s-maxage=300", "stale-while-revalidate=600");
            String etag = r.getHeaders().getETag();
            assertThat(etag).startsWith("W/\"" + ref + "-v");
            assertThat(r.getHeaders().getLastModified()).isPositive();
            ResponseEntity<String> again = get("/api/v1/seo/listings/" + ref, Map.of("If-None-Match", etag));
            assertThat(again.getStatusCode().value()).isEqualTo(304);
            assertThat(again.getBody()).isNullOrEmpty();
        });
    }

    /** UAT-118 / DEC-02: once published and now closed is 410 with the GoneInfo body the web renders. */
    @Test
    void closedListingIsGoneWithGoneInfo() {
        UUID id = createAndPublish();
        String ref = refOf(id);
        assertThat(http.delete().uri("/api/v1/properties/{id}", id).header("Authorization", ownerToken)
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);
        ResponseEntity<String> r = get("/api/v1/seo/listings/" + ref, Map.of());
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(410);
        JsonNode b = JSON.readTree(r.getBody());
        assertThat(b.get("code").asString()).isEqualTo("listing_gone");
        assertThat(b.get("ref").asString()).isEqualTo(ref);
        assertThat(b.get("status").asString()).isEqualTo("ARCHIVED");
        assertThat(b.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(b.has("closedAt")).isTrue();
        assertThat(r.getHeaders().getCacheControl()).contains("public", "max-age=300");
        assertNoContactData(r.getBody());

        JsonNode resolved = JSON.readTree(get("/api/v1/seo/listings/resolve?ref=" + ref, Map.of()).getBody());
        assertThat(resolved.get("state").asString()).isEqualTo("GONE");
    }

    /** DEC-02: never published is 404 (not 410), an unknown ref 404, a malformed ref 400. */
    @Test
    void neverPublishedUnknownAndMalformed() {
        UUID draft = create();
        String ref = refOf(draft);
        assertProblem(get("/api/v1/seo/listings/" + ref, Map.of()), 404, "listing_not_found");
        assertProblem(get("/api/v1/seo/listings/zzzzzzzz", Map.of()), 404, "listing_not_found");
        assertProblem(get("/api/v1/seo/listings/NOT-A-REF", Map.of()), 400, "invalid_parameter");
        assertProblem(get("/api/v1/seo/listings/resolve?ref=zzzzzzzz", Map.of()), 404, "listing_not_found");
    }

    /** The resolver agrees by id and by ref, and is publicly cacheable. */
    @Test
    void resolverAgreesByIdAndRef() {
        UUID id = createAndPublish();
        String ref = refOf(id);
        ResponseEntity<String> byId = get("/api/v1/seo/listings/resolve?id=" + id, Map.of());
        ResponseEntity<String> byRef = get("/api/v1/seo/listings/resolve?ref=" + ref, Map.of());
        assertThat(byId.getStatusCode().value()).as(byId.getBody()).isEqualTo(200);
        JsonNode a = JSON.readTree(byId.getBody());
        assertThat(a.get("state").asString()).isEqualTo("LIVE");
        assertThat(a.get("ref").asString()).isEqualTo(ref);
        assertThat(a.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(JSON.readTree(byRef.getBody())).isEqualTo(a);
        assertThat(byId.getHeaders().getCacheControl()).contains("public", "max-age=60");
    }

    /** UAT-011, DEC-01: the anonymous public detail has no owner block, no phone and no owner id. */
    @Test
    void publicDetailHasNoContactData() {
        UUID id = createAndPublish();
        // Wait until the seller's user replica has arrived, so contact data would be there if leaked.
        ResponseEntity<String> r = await().atMost(TIMEOUT).until(
                () -> get("/api/v1/properties/" + id, Map.of()),
                e -> e.getStatusCode().value() == 200 && e.getBody() != null && e.getBody().contains("Priya"));
        JsonNode b = JSON.readTree(r.getBody());
        assertThat(b.has("owner")).as("owner block").isFalse();
        assertThat(r.getBody()).doesNotContain(owner.toString());
        assertNoContactData(r.getBody());
        assertThat(REF.matcher(b.get("ref").asString()).matches()).isTrue();
        assertThat(b.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-bengaluru");
        assertThat(b.get("citySlug").asString()).isEqualTo("bengaluru");
        assertThat(b.get("seller").get("type").asString()).isEqualTo("OWNER");
        assertThat(r.getHeaders().getCacheControl()).contains("public", "max-age=60");
        // The seller still sees their own data on the manage view.
        ResponseEntity<String> manage = http.get().uri("/api/v1/properties/{id}/manage", id)
                .header("Authorization", ownerToken).retrieve().toEntity(String.class);
        assertThat(manage.getStatusCode().value()).isEqualTo(200);
    }

    /** UAT-111: the sitemap feed lists ACTIVE listings only, by ref and slug, and drops a closed one. */
    @Test
    void sitemapFeedListsOnlyLiveListings() {
        UUID live = createAndPublish();
        String liveRef = refOf(live);
        String draftRef = refOf(create());
        ResponseEntity<String> index = get("/api/v1/seo/sitemap/listings", Map.of());
        assertThat(index.getStatusCode().value()).as(index.getBody()).isEqualTo(200);
        assertThat(index.getHeaders().getCacheControl()).contains("public", "max-age=900");
        JsonNode shards = JSON.readTree(index.getBody()).get("shards");
        assertThat(shards.isArray() && !shards.isEmpty()).isTrue();
        List<String> refs = new java.util.ArrayList<>();
        for (JsonNode shard : shards) {
            JsonNode items = JSON.readTree(get("/api/v1/seo/sitemap/listings/" + shard.get("shard").asInt(), Map.of())
                    .getBody()).get("items");
            for (JsonNode item : items) {
                refs.add(item.get("ref").asString());
                assertThat(item.has("slug") && item.has("lastModified") && item.has("sellerType")).isTrue();
            }
        }
        assertThat(refs).contains(liveRef).doesNotContain(draftRef);
        http.delete().uri("/api/v1/properties/{id}", live).header("Authorization", ownerToken).retrieve()
                .toBodilessEntity();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            List<String> after = new java.util.ArrayList<>();
            for (JsonNode shard : JSON.readTree(get("/api/v1/seo/sitemap/listings", Map.of()).getBody()).get("shards")) {
                JSON.readTree(get("/api/v1/seo/sitemap/listings/" + shard.get("shard").asInt(), Map.of()).getBody())
                        .get("items").forEach(i -> after.add(i.get("ref").asString()));
            }
            assertThat(after).doesNotContain(liveRef);
        });
        assertProblem(get("/api/v1/seo/sitemap/listings/99999", Map.of()), 404, "shard_not_found");
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> get(String path, Map<String, String> headers) {
        var spec = http.get().uri(path);
        headers.forEach(spec::header);
        return spec.retrieve().toEntity(String.class);
    }

    static void assertNoContactData(String body) {
        assertThat(PHONE.matcher(body).find()).as("phone number in %s", body).isFalse();
        assertThat(body).as("email address").doesNotContainPattern("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\\.[A-Za-z]{2,}");
    }

    static void assertProblem(ResponseEntity<String> r, int status, String code) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(String.valueOf(r.getHeaders().getContentType())).startsWith("application/problem+json");
        assertThat(JSON.readTree(r.getBody()).get("code").asString()).isEqualTo(code);
    }

    private String refOf(UUID id) {
        JsonNode manage = http.get().uri("/api/v1/properties/{id}/manage", id).header("Authorization", ownerToken)
                .retrieve().body(JsonNode.class);
        JsonNode ref = manage == null ? null : manage.get("ref");
        assertThat(ref).as("listing payloads carry a ref (BE1-02)").isNotNull();
        assertThat(REF.matcher(ref.asString()).matches()).as("ref %s", ref).isTrue();
        return ref.asString();
    }

    private UUID create() {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", ownerToken)
                .body(listingBody()).retrieve().body(JsonNode.class);
        return UUID.fromString(created.get("id").asString());
    }

    private UUID createAndPublish() {
        UUID id = create();
        http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "PENDING_REVIEW")).retrieve().toBodilessEntity();
        var live = http.patch().uri("/api/v1/properties/{id}/status", id).header("Authorization", ownerToken)
                .body(Map.of("status", "ACTIVE")).retrieve().toEntity(String.class);
        assertThat(live.getStatusCode().value()).as("publish: %s", live.getBody()).isEqualTo(200);
        return id;
    }

    static Map<String, Object> listingBody() {
        return new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat on a quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("pincode", "560034"), Map.entry("latitude", 12.9352), Map.entry("longitude", 77.6245),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))));
    }

    /**
     * Red-first contract tests (QA1-E, DEC-33). A test listed in {@code scripts/contract/it-pending.properties}
     * waits on an unmerged ticket: when it fails it is reported as aborted ("PENDING … waiting on BE1-04") instead
     * of failing the build; when it passes it is reported as FIXED (delete its line). With
     * {@code -Dnivas.pending.strict=true} or {@code NIVAS_PENDING_STRICT=true} (release candidate) both fail.
     * A test that is not listed runs as a normal test.
     */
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
