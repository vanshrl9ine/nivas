package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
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

/**
 * The public listing pages for the web's server renderer (§3.2, BE1-04; UAT-117,
 * UAT-118, UAT-122, UAT-123): every field, nothing private, 410 for listings
 * that were live, 404 for ones that never were, a version ETag with 304, and
 * no view recorded. Also the sitemap listing feed (§3.3, BE1-06; UAT-111).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class SeoListingFlowIT {

    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final String LIVE_CACHE = "public, max-age=60, s-maxage=300, stale-while-revalidate=600";
    static final java.util.regex.Pattern PHONE = java.util.regex.Pattern.compile("(\\+91[\\s-]?)?[6-9]\\d{9}");

    static final Set<String> FIELDS = Set.of("id", "ref", "slug", "status", "listingType", "propertyType", "title",
            "description", "price", "pricePerSqft", "maintenanceMonthly", "securityDeposit", "priceNegotiable",
            "availableFrom", "bedrooms", "bathrooms", "balconies", "furnishing", "carpetAreaSqft",
            "builtUpAreaSqft", "floorNumber", "totalFloors", "ageYears", "facing", "possessionStatus",
            "tenantPreference", "reraId", "city", "locality", "addressVisibility", "addressLine", "pincode",
            "latitude", "longitude", "amenities", "images", "seller", "contactPreference", "publishedAt",
            "updatedAt", "expiresAt");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    com.nivas.catalog.PropertyService propertyService;

    @Autowired
    com.nivas.place.PlaceDirectory places;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    @Test
    void liveListingHasEveryFieldAndNothingPrivate() {
        Seller seller = seller(Role.OWNER, "Priya Sharma");
        Listing listing = live(seller, Map.of());

        ResponseEntity<String> raw = get("/api/v1/seo/listings/" + listing.ref());
        assertThat(raw.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(raw.getHeaders().getCacheControl()).isEqualTo(LIVE_CACHE);
        assertThat(raw.getHeaders().getETag()).matches("^W/\"" + listing.ref() + "-v\\d+-p\\d+-s\\d+\"$");
        assertThat(raw.getHeaders().getLastModified()).isPositive();

        // No phone number and no email anywhere. (The listing's own id is a
        // random UUID that could hold ten digits in a row; it is not contact data.)
        String body = raw.getBody().replace(listing.id().toString(), "");
        assertThat(PHONE.matcher(body).find()).as(body).isFalse();
        assertThat(body).doesNotContain("@").doesNotContain(seller.id().toString())
                .doesNotContain("viewCount").doesNotContain("\"owner\"").doesNotContain("Sharma");

        JsonNode json = codec.objectMapper().readTree(raw.getBody());
        Set<String> names = new java.util.HashSet<>();
        json.properties().forEach(entry -> names.add(entry.getKey()));
        assertThat(names).isEqualTo(FIELDS);
        assertThat(json.get("ref").asString()).isEqualTo(listing.ref());
        assertThat(json.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(json.get("city").get("slug").asString()).isEqualTo("bengaluru");
        assertThat(json.get("locality").get("urlSlug").asString()).isEqualTo("koramangala");
        assertThat(json.get("addressVisibility").asString()).isEqualTo("PRIVATE");
        assertThat(json.get("addressLine").isNull()).isTrue();
        assertThat(json.get("latitude").asDouble()).isEqualTo(12.94);
        assertThat(json.get("longitude").asDouble()).isEqualTo(77.62);
        assertThat(json.get("seller").get("displayName").asString()).isEqualTo("Priya S.");
        assertThat(json.get("seller").get("type").asString()).isEqualTo("OWNER");
        assertThat(json.get("seller").get("phoneVerified").asBoolean()).isTrue();
        assertThat(json.get("seller").get("agencyName").isNull()).isTrue();
        assertThat(json.get("contactPreference").asString()).isEqualTo("PHONE_AND_ENQUIRY");
        assertThat(json.get("images").get(0).has("og")).isFalse();
        assertThat(json.get("images").get(0).get("url").asString()).isEqualTo("https://cdn.test/1.jpg");
    }

    @Test
    void etagRevalidatesAndAPriceEditChangesIt() {
        Seller seller = seller(Role.OWNER, "Arun Rao");
        Listing listing = live(seller, Map.of());
        String etag = get("/api/v1/seo/listings/" + listing.ref()).getHeaders().getETag();

        ResponseEntity<String> again = http.get().uri("/api/v1/seo/listings/" + listing.ref())
                .header(HttpHeaders.IF_NONE_MATCH, etag).retrieve().toEntity(String.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(again.getBody()).isNull();
        assertThat(again.getHeaders().getCacheControl()).isEqualTo(LIVE_CACHE);

        var edited = http.put().uri("/api/v1/properties/{id}", listing.id()).header("Authorization", seller.token())
                .body(body(Map.of("price", 52000))).retrieve().toBodilessEntity();
        assertThat(edited.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> changed = http.get().uri("/api/v1/seo/listings/" + listing.ref())
                .header(HttpHeaders.IF_NONE_MATCH, etag).retrieve().toEntity(String.class);
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(changed.getHeaders().getETag()).isNotEqualTo(etag);
    }

    /**
     * B1-W1-5: the body also carries place names and URL slugs and the seller's
     * public details, so a change to either is a new ETag even though the
     * listing row did not change.
     */
    @Test
    void etagChangesWithThePlacesRegistryAndTheSeller() {
        Seller seller = seller(Role.OWNER, "Kavya Nair");
        Listing listing = live(seller, Map.of());
        String url = "/api/v1/seo/listings/" + listing.ref();
        String first = get(url).getHeaders().getETag();

        try {
            jdbc.update("""
                    INSERT INTO localities (slug, name, city, state, latitude, longitude)
                    VALUES ('pune-qa-seo-etag', 'QA Seo Etag', 'Pune', 'Maharashtra', 18.5, 73.8)
                    """);
            places.refreshIfChanged();
            ResponseEntity<String> afterPlaces = http.get().uri(url).header(HttpHeaders.IF_NONE_MATCH, first)
                    .retrieve().toEntity(String.class);
            assertThat(afterPlaces.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(afterPlaces.getHeaders().getETag()).isNotEqualTo(first);
        } finally {
            jdbc.update("DELETE FROM localities WHERE slug = 'pune-qa-seo-etag'");
            places.refreshIfChanged();
        }

        String second = get(url).getHeaders().getETag();
        // The seller's name changes in identity: a newer user event.
        replicate(seller.id(), 2, new UserChanged(seller.id(), seller.id() + "@example.test", "Kavya Menon",
                "+919812345678", true, Role.OWNER, true, true, null, null, null));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT source_version FROM seller_profiles WHERE user_id = ?", Long.class, seller.id()) == 2);
        ResponseEntity<String> afterSeller = http.get().uri(url).header(HttpHeaders.IF_NONE_MATCH, second)
                .retrieve().toEntity(String.class);
        assertThat(afterSeller.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(afterSeller.getHeaders().getETag()).isNotEqualTo(second);
        assertThat(afterSeller.getBody()).contains("Kavya M.");
        // And it still revalidates.
        assertThat(http.get().uri(url).header(HttpHeaders.IF_NONE_MATCH, afterSeller.getHeaders().getETag())
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(jdbc.queryForObject("SELECT version FROM properties WHERE id = ?", Long.class, listing.id()))
                .as("the listing row itself did not change").isEqualTo(
                        Long.parseLong(first.replaceAll(".*-v(\\d+)-p.*", "$1")));
    }

    @Test
    void readingDoesNotCountAView() {
        Seller seller = seller(Role.OWNER, "Meera Iyer");
        Listing listing = live(seller, Map.of());
        for (int i = 0; i < 5; i++) {
            assertThat(get("/api/v1/seo/listings/" + listing.ref()).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(get("/api/v1/seo/listings/resolve?ref=" + listing.ref()).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        assertThat(redis.opsForHash().get("nivas:views:pending", listing.id().toString())).isNull();
        assertThat(jdbc.queryForObject("SELECT view_count FROM properties WHERE id = ?", Long.class, listing.id()))
                .isZero();
    }

    @Test
    void closedListingsAreGoneAndUnpublishedOnesAreNotFound() {
        Listing rented = live(seller(Role.OWNER, "R One"), Map.of());
        patchStatus(rented, "RENTED");
        Listing archived = live(seller(Role.OWNER, "A Two"), Map.of());
        assertThat(http.delete().uri("/api/v1/properties/{id}", archived.id())
                .header("Authorization", archived.seller().token()).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        Listing expired = live(seller(Role.OWNER, "E Three"), Map.of());
        jdbc.update("UPDATE properties SET expires_at = now() - interval '1 minute' WHERE id = ?", expired.id());
        assertThat(propertyService.expire(expired.id())).isTrue();

        for (Listing gone : List.of(rented, archived, expired)) {
            ResponseEntity<JsonNode> response = getJson("/api/v1/seo/listings/" + gone.ref());
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
            assertThat(response.getHeaders().getContentType().toString()).startsWith("application/json");
            assertThat(response.getHeaders().getCacheControl()).isEqualTo("public, max-age=300");
            JsonNode body = response.getBody();
            assertThat(body.get("code").asString()).isEqualTo("listing_gone");
            assertThat(body.get("ref").asString()).isEqualTo(gone.ref());
            assertThat(body.get("citySlug").asString()).isEqualTo("bengaluru");
            assertThat(body.get("localityUrlSlug").asString()).isEqualTo("koramangala");
            assertThat(body.get("closedAt").isNull()).isFalse();
            assertThat(body.get("bedrooms").asInt()).isEqualTo(2);

            JsonNode resolved = getJson("/api/v1/seo/listings/resolve?ref=" + gone.ref()).getBody();
            assertThat(resolved.get("state").asString()).isEqualTo("GONE");
            assertThat(resolved.get("status").asString()).isEqualTo(body.get("status").asString());
        }
        assertThat(getJson("/api/v1/seo/listings/" + rented.ref()).getBody().get("status").asString())
                .isEqualTo("RENTED");

        // Never published: a draft, one in review, and a draft archived before publishing.
        Seller other = seller(Role.OWNER, "D Four");
        Listing draft = draft(other, Map.of());
        Listing review = draft(other, Map.of());
        patchStatus(review, "PENDING_REVIEW");
        Listing neverLive = draft(other, Map.of());
        patchStatus(neverLive, "ARCHIVED");
        for (Listing hidden : List.of(draft, review, neverLive)) {
            ResponseEntity<JsonNode> response = getJson("/api/v1/seo/listings/" + hidden.ref());
            assertThat(response.getStatusCode()).as(hidden.ref()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(response.getBody().get("code").asString()).isEqualTo("listing_not_found");
            assertThat(getJson("/api/v1/seo/listings/resolve?id=" + hidden.id()).getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(getJson("/api/v1/seo/listings/zzzzzzzz").getBody().get("code").asString())
                .isEqualTo("listing_not_found");
        for (String malformed : List.of("abc", "NOT-A-REF", "k7m2x9qL")) {
            ResponseEntity<JsonNode> response = getJson("/api/v1/seo/listings/" + malformed);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().get("code").asString()).isEqualTo("invalid_parameter");
        }
    }

    @Test
    void resolveByRefAndByIdAgree() {
        Listing listing = live(seller(Role.OWNER, "Kiran Das"), Map.of());

        ResponseEntity<JsonNode> byRef = getJson("/api/v1/seo/listings/resolve?ref=" + listing.ref());
        ResponseEntity<JsonNode> byId = getJson("/api/v1/seo/listings/resolve?id=" + listing.id());
        assertThat(byRef.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(byRef.getHeaders().getCacheControl()).isEqualTo("public, max-age=60");
        assertThat(byRef.getBody()).isEqualTo(byId.getBody());
        JsonNode body = byRef.getBody();
        assertThat(body.get("state").asString()).isEqualTo("LIVE");
        assertThat(body.get("id").asString()).isEqualTo(listing.id().toString());
        assertThat(body.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(body.has("status")).isFalse();
        assertThat(body.has("closedAt")).isFalse();

        assertThat(getJson("/api/v1/seo/listings/resolve").getBody().get("code").asString())
                .isEqualTo("invalid_parameter");
        assertThat(getJson("/api/v1/seo/listings/resolve?ref=NOT-A-REF").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getJson("/api/v1/seo/listings/resolve?id=not-a-uuid").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(getJson("/api/v1/seo/listings/resolve?id=" + UUID.randomUUID()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void anAgentShowsAgencyDetails() {
        Seller agent = seller(Role.AGENT, "Ravi Kumar");
        Listing listing = live(agent, Map.of());

        JsonNode detail = getJson("/api/v1/seo/listings/" + listing.ref()).getBody();
        // BE1-16: an agent's address is public by default, to 3 decimals.
        assertThat(detail.get("addressVisibility").asString()).isEqualTo("PUBLIC");
        assertThat(detail.get("addressLine").asString()).isEqualTo("12, 80 Feet Road");
        assertThat(detail.get("latitude").asDouble()).isEqualTo(12.935);
        JsonNode seller = detail.get("seller");
        assertThat(seller.get("type").asString()).isEqualTo("AGENT");
        assertThat(seller.get("displayName").asString()).isEqualTo("Ravi K.");
        assertThat(seller.get("agencyName").asString()).isEqualTo("Southside Homes");
        assertThat(seller.get("reraNumber").asString()).isEqualTo("PRM/KA/RERA/1251/309/AG/180223/001234");
        assertThat(seller.get("reraState").asString()).isEqualTo("Karnataka");
    }

    @Test
    void sitemapFeedListsLiveListingsInStableShards() {
        Seller owner = seller(Role.OWNER, "Sita Rao");
        Seller agent = seller(Role.AGENT, "Ravi Kumar");
        Listing ownerListing = live(owner, Map.of());
        List<Map<String, String>> sixImages = new java.util.ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            sixImages.add(Map.of("url", "https://cdn.test/agent-" + i + ".jpg"));
        }
        Listing agentListing = live(agent, Map.of("images", sixImages, "listingType", "SALE",
                "propertyType", "VILLA", "bedrooms", 3, "price", 25000000));
        // The free plan allows one live listing per seller.
        Listing toArchive = live(seller(Role.OWNER, "Tara One"), Map.of());
        // A listing from before cities were validated, in a city outside the registry.
        Listing outside = live(seller(Role.OWNER, "Omar Two"), Map.of());
        jdbc.update("UPDATE properties SET city = 'qatown18588', locality_id = NULL WHERE id = ?", outside.id());
        Listing draft = draft(owner, Map.of());

        ResponseEntity<JsonNode> index = getJson("/api/v1/seo/sitemap/listings");
        assertThat(index.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(index.getHeaders().getCacheControl()).isEqualTo("public, max-age=900");
        assertThat(index.getBody().get("shardSize").asInt()).isEqualTo(10000);

        // Counts are ACTIVE listings in active registry cities, and every shard's items agree.
        Map<String, Long> before = feed();
        long total = 0;
        for (JsonNode shard : index.getBody().get("shards")) {
            total += shard.get("count").asLong();
        }
        assertThat(total).isEqualTo(before.size()).isEqualTo(jdbc.queryForObject(
                "SELECT count(*) FROM properties p JOIN cities c ON c.name = p.city "
                        + "WHERE p.status = 'ACTIVE' AND c.active", Long.class));
        assertThat(before).containsKeys(ownerListing.ref(), agentListing.ref(), toArchive.ref())
                .doesNotContainKeys(outside.ref(), draft.ref());

        JsonNode ownerItem = item(ownerListing);
        assertThat(ownerItem.get("slug").asString()).isEqualTo("2-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(ownerItem.get("propertyType").asString()).isEqualTo("APARTMENT");
        assertThat(ownerItem.get("listingType").asString()).isEqualTo("RENT");
        assertThat(ownerItem.get("sellerType").asString()).isEqualTo("OWNER");
        assertThat(java.time.Instant.parse(ownerItem.get("lastModified").asString())).isEqualTo(jdbc.queryForObject(
                "SELECT updated_at FROM properties WHERE id = ?", java.sql.Timestamp.class, ownerListing.id())
                .toInstant());
        assertThat(ownerItem.get("images").get(0).asString()).isEqualTo("https://cdn.test/1.jpg");
        Set<String> itemFields = new java.util.HashSet<>();
        ownerItem.properties().forEach(entry -> itemFields.add(entry.getKey()));
        assertThat(itemFields).containsExactlyInAnyOrder("ref", "slug", "propertyType", "listingType", "sellerType",
                "lastModified", "images");

        JsonNode agentItem = item(agentListing);
        assertThat(agentItem.get("sellerType").asString()).isEqualTo("AGENT");
        assertThat(agentItem.get("slug").asString()).isEqualTo("3-bhk-villa-for-sale-in-koramangala-bengaluru");
        assertThat(agentItem.get("images")).hasSize(5);
        assertThat(agentItem.get("images").get(0).asString()).isEqualTo("https://cdn.test/agent-1.jpg");
        assertThat(agentItem.get("images").get(4).asString()).isEqualTo("https://cdn.test/agent-5.jpg");

        // Items come in listing_no order.
        for (JsonNode shard : index.getBody().get("shards")) {
            List<Long> numbers = new java.util.ArrayList<>();
            for (JsonNode item : getJson("/api/v1/seo/sitemap/listings/" + shard.get("shard").asLong()).getBody()
                    .get("items")) {
                numbers.add(jdbc.queryForObject("SELECT listing_no FROM properties WHERE public_ref = ?", Long.class,
                        item.get("ref").asString()));
            }
            assertThat(numbers).isSorted();
        }

        // Archiving takes a listing out.
        assertThat(http.delete().uri("/api/v1/properties/{id}", toArchive.id())
                .header("Authorization", toArchive.seller().token()).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(feed()).doesNotContainKey(toArchive.ref());

        // New listings straddling a shard boundary land in the last shards; nothing already listed moves.
        Map<String, Long> settled = feed();
        long next = jdbc.queryForObject("SELECT max(listing_no) FROM properties", Long.class) / 10000 + 1;
        jdbc.queryForObject("SELECT setval(pg_get_serial_sequence('properties', 'listing_no'), ?)", Long.class,
                next * 10000 - 3);
        List<Seller> newSellers = List.of(seller(Role.OWNER, "New One"), seller(Role.OWNER, "New Two"),
                seller(Role.OWNER, "New Three"));
        List<Listing> added = newSellers.stream().map(seller -> live(seller, Map.of())).toList();
        Map<String, Long> after = feed();
        settled.forEach((ref, shard) -> assertThat(after.get(ref)).as(ref).isEqualTo(shard));
        assertThat(after.get(added.get(0).ref())).isEqualTo(next - 1);
        assertThat(after.get(added.get(1).ref())).isEqualTo(next - 1);
        assertThat(after.get(added.get(2).ref())).isEqualTo(next);
        JsonNode shards = getJson("/api/v1/seo/sitemap/listings").getBody().get("shards");
        JsonNode lastShard = shards.get(shards.size() - 1);
        assertThat(lastShard.get("shard").asLong()).isEqualTo(next);
        assertThat(lastShard.get("count").asLong()).isEqualTo(1);
        assertThat(java.time.Instant.parse(lastShard.get("lastModified").asString())).isEqualTo(jdbc.queryForObject(
                "SELECT updated_at FROM properties WHERE id = ?", java.sql.Timestamp.class, added.get(2).id())
                .toInstant());

        // Shards with no members are 404 shard_not_found; a non-number is 400.
        for (String missing : List.of("99999", String.valueOf(next + 1), "-1")) {
            ResponseEntity<JsonNode> response = getJson("/api/v1/seo/sitemap/listings/" + missing);
            assertThat(response.getStatusCode()).as(missing).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(response.getBody().get("code").asString()).isEqualTo("shard_not_found");
            assertThat(response.getBody().get("detail").asString()).isEqualTo("No such shard");
        }
        assertThat(getJson("/api/v1/seo/sitemap/listings/zero").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // -- helpers -------------------------------------------------------------

    record Seller(UUID id, String token) {
    }

    record Listing(UUID id, String ref, Seller seller) {
    }

    Seller seller(Role role, String name) {
        UUID id = UUID.randomUUID();
        boolean agent = role == Role.AGENT;
        replicate(id, new UserChanged(id, id + "@example.test", name, "+919812345678", true, role, true, true,
                agent ? "Southside Homes" : null, agent ? "PRM/KA/RERA/1251/309/AG/180223/001234" : null,
                agent ? "Karnataka" : null));
        await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM seller_profiles WHERE user_id = ?", Long.class, id) == 1);
        return new Seller(id, TestTokens.bearer(TestTokens.user(id, role)));
    }

    Listing draft(Seller seller, Map<String, Object> overrides) {
        JsonNode created = http.post().uri("/api/v1/properties").header("Authorization", seller.token())
                .body(body(overrides)).retrieve().body(JsonNode.class);
        return new Listing(UUID.fromString(created.get("id").asString()), created.get("ref").asString(), seller);
    }

    Listing live(Seller seller, Map<String, Object> overrides) {
        Listing listing = draft(seller, overrides);
        patchStatus(listing, "PENDING_REVIEW");
        patchStatus(listing, "ACTIVE");
        return listing;
    }

    void patchStatus(Listing listing, String status) {
        var response = http.patch().uri("/api/v1/properties/{id}/status", listing.id())
                .header("Authorization", listing.seller().token()).body(Map.of("status", status))
                .retrieve().toEntity(String.class);
        assertThat(response.getStatusCode()).as("%s: %s", status, response.getBody()).isEqualTo(HttpStatus.OK);
    }

    Map<String, Object> body(Map<String, Object> overrides) {
        UUID koramangala = jdbc.queryForObject("SELECT id FROM localities WHERE slug = 'bengaluru-koramangala'",
                UUID.class);
        Map<String, Object> body = new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("localityId", koramangala), Map.entry("addressLine", "12, 80 Feet Road"),
                Map.entry("pincode", "560034"),
                Map.entry("latitude", 12.9352), Map.entry("longitude", 77.6245),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/1.jpg")))));
        body.putAll(overrides);
        return body;
    }

    void replicate(UUID aggregate, Object payload) {
        replicate(aggregate, 1, payload);
    }

    void replicate(UUID aggregate, long version, Object payload) {
        var envelope = codec.envelope(EventTypes.USER_UPDATED, aggregate.toString(), version, payload);
        kafka.send(Topics.USER, aggregate.toString(), codec.write(envelope)).join();
    }

    /** Every ref in the sitemap feed, with its shard. */
    Map<String, Long> feed() {
        Map<String, Long> refs = new HashMap<>();
        for (JsonNode shard : getJson("/api/v1/seo/sitemap/listings").getBody().get("shards")) {
            long number = shard.get("shard").asLong();
            ResponseEntity<JsonNode> page = getJson("/api/v1/seo/sitemap/listings/" + number);
            assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(page.getHeaders().getCacheControl()).isEqualTo("public, max-age=900");
            assertThat(page.getBody().get("shard").asLong()).isEqualTo(number);
            assertThat(page.getBody().get("items")).hasSize(shard.get("count").asInt());
            for (JsonNode item : page.getBody().get("items")) {
                assertThat(refs.put(item.get("ref").asString(), number)).isNull();
            }
        }
        return refs;
    }

    JsonNode item(Listing listing) {
        long shard = jdbc.queryForObject("SELECT listing_no / 10000 FROM properties WHERE id = ?", Long.class,
                listing.id());
        for (JsonNode item : getJson("/api/v1/seo/sitemap/listings/" + shard).getBody().get("items")) {
            if (item.get("ref").asString().equals(listing.ref())) {
                return item;
            }
        }
        throw new AssertionError(listing.ref() + " is not in shard " + shard);
    }

    ResponseEntity<String> get(String uri) {
        return http.get().uri(uri).retrieve().toEntity(String.class);
    }

    ResponseEntity<JsonNode> getJson(String uri) {
        return http.get().uri(uri).retrieve().toEntity(JsonNode.class);
    }
}
