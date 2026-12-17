package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.GpsDirectory;
import com.nivas.contracts.identity.Role;
import com.nivas.media.FakeS3;
import com.nivas.media.MediaCleanup;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * Photo uploads end to end (§3.13, BE1-14; UAT-185 to UAT-188) against an
 * in-process S3 stand-in that checks presigned signatures (DEC-40). The same
 * storage calls run against a real MinIO in {@code MinioStorageIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(OutputCaptureExtension.class)
class MediaFlowIT {

    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final String ACCESS_KEY = "dev-only-test-media-key";
    static final String SECRET_KEY = "dev-only-test-media-secret-change-me";
    static final FakeS3 S3 = start();

    static FakeS3 start() {
        try {
            return new FakeS3(SECRET_KEY);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("NIVAS_MEDIA_UPLOADS_ENABLED", () -> "true");
        registry.add("NIVAS_MEDIA_S3_ENDPOINT", S3::endpoint);
        registry.add("NIVAS_MEDIA_S3_REGION", () -> "ap-south-1");
        registry.add("NIVAS_MEDIA_S3_PATH_STYLE", () -> "true");
        registry.add("NIVAS_MEDIA_S3_ACCESS_KEY", () -> ACCESS_KEY);
        registry.add("NIVAS_MEDIA_S3_SECRET_KEY", () -> SECRET_KEY);
        registry.add("NIVAS_MEDIA_BUCKET_UPLOADS", () -> "nivas-uploads");
        registry.add("NIVAS_MEDIA_BUCKET_PUBLIC", () -> "nivas-media");
        registry.add("NIVAS_MEDIA_BASE_URL", () -> S3.endpoint() + "/nivas-media");
        registry.add("NIVAS_MEDIA_ORPHAN_TTL", () -> "PT1S");
        registry.add("nivas.media.worker.poll-interval", () -> "PT0.2S");
    }

    @AfterAll
    static void stop() {
        S3.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MediaCleanup cleanup;

    RestClient http;
    final HttpClient browser = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    @Test
    void jpegPngAndWebpBecomeCleanDerivatives() throws Exception {
        // Readiness says uploads are on, and nothing about where they go (§A5.0).
        String readiness = http.get().uri("/actuator/health/readiness").retrieve().body(String.class);
        assertThat(readiness).contains("\"media\":\"enabled\"").doesNotContain("nivas-media")
                .doesNotContain("127.0.0.1");

        String seller = token(UUID.randomUUID());
        ResponseEntity<JsonNode> config = http.get().uri("/api/v1/media/config").retrieve().toEntity(JsonNode.class);
        assertThat(config.getHeaders().getCacheControl()).isEqualTo("public, max-age=300");
        assertThat(config.getBody().get("enabled").asBoolean()).isTrue();
        assertThat(config.getBody().get("maxBytes").asLong()).isEqualTo(10485760);
        assertThat(config.getBody().get("maxPerListing").asInt()).isEqualTo(20);

        Map<String, byte[]> inputs = Map.of(
                "image/jpeg", resource("photo-gps.jpg"),
                "image/png", com.nivas.media.ImageProcessorTestImages.png(1700, 1200),
                "image/webp", resource("photo.webp"));
        for (Map.Entry<String, byte[]> input : inputs.entrySet()) {
            UUID id = uploadAndComplete(seller, input.getKey(), input.getValue());
            JsonNode status = awaitDone(seller, id);
            assertThat(status.get("status").asString()).as(input.getKey()).isEqualTo("READY");
            assertThat(status.get("reason").isNull()).isTrue();
            String base = S3.endpoint() + "/nivas-media/m/" + id + "/";
            assertThat(status.get("image").get("url").asString()).isEqualTo(base + "1600.jpg");
            assertThat(status.get("image").get("og").asString()).isEqualTo(base + "og.jpg");
            for (String width : List.of("320", "640", "1024", "1600")) {
                assertThat(status.get("image").get("srcset").get(width).asString()).isEqualTo(base + width + ".jpg");
            }
            for (String name : List.of("320.jpg", "640.jpg", "1024.jpg", "1600.jpg", "og.jpg")) {
                FakeS3.StoredObject derivative = S3.get("nivas-media", "m/" + id + "/" + name);
                assertThat(derivative).as(name).isNotNull();
                assertThat(derivative.contentType()).isEqualTo("image/jpeg");
                assertThat(derivative.cacheControl()).isEqualTo("public, max-age=31536000, immutable");
                Metadata metadata = ImageMetadataReader.readMetadata(new ByteArrayInputStream(derivative.bytes()));
                assertThat(metadata.getFirstDirectoryOfType(GpsDirectory.class)).isNull();
                assertThat(metadata.getFirstDirectoryOfType(ExifIFD0Directory.class)).isNull();
            }
            // The original is gone; only re-encoded bytes are kept.
            assertThat(jdbc.queryForObject("SELECT dhash IS NOT NULL FROM media_uploads WHERE id = ?",
                    Boolean.class, id)).isTrue();
            assertThat(S3.exists("nivas-uploads", uploadKey(id))).isFalse();
        }
    }

    @Test
    void refusedUploads() throws Exception {
        UUID owner = UUID.randomUUID();
        String seller = token(owner);
        assertThat(request(seller, "image/jpeg", 11L * 1024 * 1024).getBody().get("code").asString())
                .isEqualTo("file_too_large");
        ResponseEntity<JsonNode> heic = request(seller, "image/heic", 2_000_000);
        assertThat(heic.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(heic.getBody().get("code").asString()).isEqualTo("unsupported_type");
        assertThat(heic.getBody().get("detail").asString()).contains("HEIC");
        assertThat(request(seller, "application/pdf", 2_000).getBody().get("code").asString())
                .isEqualTo("unsupported_type");
        assertThat(http.post().uri("/api/v1/media/uploads").body(Map.of("contentType", "image/jpeg",
                "sizeBytes", 1000)).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // An executable renamed .jpg is judged by its bytes.
        byte[] exe = new byte[4096];
        exe[0] = 'M';
        exe[1] = 'Z';
        UUID program = uploadAndComplete(seller, "image/jpeg", exe);
        JsonNode rejected = awaitDone(seller, program);
        assertThat(rejected.get("status").asString()).isEqualTo("REJECTED");
        assertThat(rejected.get("reason").asString()).isEqualTo("unsupported_type");
        assertThat(rejected.get("image").isNull()).isTrue();
        assertThat(S3.exists("nivas-uploads", "incoming/" + owner + "/" + program)).isFalse();

        UUID small = uploadAndComplete(seller, "image/jpeg", com.nivas.media.ImageProcessorTestImages.jpeg(400, 300));
        assertThat(awaitDone(seller, small).get("reason").asString()).isEqualTo("too_small");

        // Completing before the PUT, or someone else's upload.
        JsonNode ticket = request(seller, "image/jpeg", 5000).getBody();
        UUID pending = UUID.fromString(ticket.get("uploadId").asString());
        ResponseEntity<JsonNode> missing = complete(seller, pending);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(missing.getBody().get("code").asString()).isEqualTo("upload_missing");
        assertThat(complete(token(UUID.randomUUID()), pending).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // A store that does not enforce the signed length: fewer bytes than declared
        // are judged by the worker; more than declared are never accepted.
        JsonNode shortTicket = request(seller, "image/jpeg", 64).getBody();
        UUID shortId = UUID.fromString(shortTicket.get("uploadId").asString());
        S3.put("nivas-uploads", "incoming/" + owner + "/" + shortId, "not a jpeg, just text".getBytes(),
                "image/jpeg");
        assertThat(complete(seller, shortId).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(awaitDone(seller, shortId).get("reason").asString()).isEqualTo("unsupported_type");
        JsonNode longTicket = request(seller, "image/jpeg", 16).getBody();
        UUID longId = UUID.fromString(longTicket.get("uploadId").asString());
        S3.put("nivas-uploads", "incoming/" + owner + "/" + longId, new byte[17], "image/jpeg");
        assertThat(complete(seller, longId).getBody().get("code").asString()).isEqualTo("upload_missing");
        assertThat(http.get().uri("/api/v1/media/uploads/{id}", pending)
                .header("Authorization", token(UUID.randomUUID())).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void storageHoldsThePresignedUrlToItsKeyTypeAndLength() throws Exception {
        String seller = token(UUID.randomUUID());
        byte[] photo = com.nivas.media.ImageProcessorTestImages.jpeg(1200, 900);
        JsonNode ticket = request(seller, "image/jpeg", photo.length).getBody();
        String url = ticket.get("upload").get("url").asString();
        UUID id = UUID.fromString(ticket.get("uploadId").asString());
        assertThat(ticket.get("upload").get("method").asString()).isEqualTo("PUT");
        assertThat(ticket.get("upload").get("headers").get("Content-Type").asString()).isEqualTo("image/jpeg");
        Instant expires = Instant.parse(ticket.get("expiresAt").asString());
        assertThat(expires).isBetween(Instant.now().plusSeconds(240), Instant.now().plusSeconds(301));
        assertThat(url).contains("X-Amz-Expires=300");

        assertThat(put(url.replace(id.toString(), UUID.randomUUID().toString()), "image/jpeg", photo))
                .isEqualTo(403);
        byte[] bigger = java.util.Arrays.copyOf(photo, photo.length + 1000);
        assertThat(put(url, "image/jpeg", bigger)).isEqualTo(403);
        assertThat(put(url, "image/png", photo)).isEqualTo(403);
        assertThat(S3.exists("nivas-uploads", uploadKey(id))).isFalse();
        assertThat(put(url, "image/jpeg", photo)).isEqualTo(200);
        assertThat(complete(seller, id).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    /**
     * Review B1-W2-6: a takedown for a legal request deletes the listing's public
     * photo files at once; any other takedown takes them off the listing so
     * cleanup deletes them after the grace period; a restore keeps only photos
     * that still exist.
     */
    @Test
    void takedownsReleaseTheListingsPhotos() throws Exception {
        UUID owner = UUID.randomUUID();
        String seller = token(owner);
        String admin = com.nivas.testsupport.TestTokens.bearer(com.nivas.testsupport.TestTokens.user(UUID.randomUUID(),
                com.nivas.contracts.identity.Role.ADMIN));
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            UUID id = uploadAndComplete(seller, "image/jpeg", com.nivas.media.ImageProcessorTestImages.jpeg(1700, 1200));
            assertThat(awaitDone(seller, id).get("status").asString()).isEqualTo("READY");
            ids.add(id);
        }
        UUID legal = UUID.fromString(createListing(seller, List.of(Map.of("mediaId", ids.get(0).toString())))
                .getBody().get("id").asString());
        UUID fraud = UUID.fromString(createListing(seller, List.of(Map.of("mediaId", ids.get(1).toString()),
                Map.of("url", "https://cdn.test/kept.jpg"))).getBody().get("id").asString());

        assertThat(http.post().uri("/api/v1/admin/listings/{id}/takedown", legal).header("Authorization", admin)
                .body(Map.of("reasonCode", "LEGAL_REQUEST")).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT status FROM media_uploads WHERE id = ?", String.class, ids.get(0)))
                .isEqualTo("DELETED");
        await().atMost(java.time.Duration.ofSeconds(10))
                .until(() -> !S3.exists("nivas-media", "m/" + ids.get(0) + "/1600.jpg"));
        assertThat(S3.exists("nivas-media", "m/" + ids.get(0) + "/og.jpg")).isFalse();

        assertThat(http.post().uri("/api/v1/admin/listings/{id}/takedown", fraud).header("Authorization", admin)
                .body(Map.of("reasonCode", "FRAUD")).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT attached_property_id IS NULL AND detached_at IS NOT NULL "
                + "AND status = 'READY' FROM media_uploads WHERE id = ?", Boolean.class, ids.get(1))).isTrue();
        assertThat(S3.exists("nivas-media", "m/" + ids.get(1) + "/1600.jpg")).isTrue();
        JsonNode audit = http.get().uri("/api/v1/admin/moderation/audit?listingId={id}", legal)
                .header("Authorization", admin).retrieve().body(JsonNode.class);
        assertThat(audit.get(0).get("note").asString()).contains("removed from public storage");

        // Restored: the photo that still exists is attached again; the deleted one is gone from the listing.
        http.post().uri("/api/v1/admin/listings/{id}/restore", fraud).header("Authorization", admin).retrieve()
                .toBodilessEntity();
        assertThat(jdbc.queryForObject("SELECT attached_property_id FROM media_uploads WHERE id = ?", UUID.class,
                ids.get(1))).isEqualTo(fraud);
        http.post().uri("/api/v1/admin/listings/{id}/restore", legal).header("Authorization", admin).retrieve()
                .toBodilessEntity();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM property_images WHERE property_id = ?", Long.class,
                legal)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM property_images WHERE property_id = ?", Long.class,
                fraud)).isEqualTo(2L);
    }

    @Test
    void readyPhotosAttachToTheirOwnersListings() throws Exception {
        UUID owner = UUID.randomUUID();
        String seller = token(owner);
        List<UUID> ready = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            UUID id = uploadAndComplete(seller, "image/jpeg", com.nivas.media.ImageProcessorTestImages.jpeg(1700, 1200));
            assertThat(awaitDone(seller, id).get("status").asString()).isEqualTo("READY");
            ready.add(id);
        }
        ResponseEntity<JsonNode> created = createListing(seller, List.of(
                Map.of("mediaId", ready.get(0).toString(), "caption", "Living room"),
                Map.of("url", "https://cdn.test/pasted.jpg")));
        assertThat(created.getStatusCode()).as("%s", created.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode first = created.getBody().get("images").get(0);
        assertThat(first.get("url").asString())
                .isEqualTo(S3.endpoint() + "/nivas-media/m/" + ready.get(0) + "/1600.jpg");
        assertThat(first.get("width").asInt()).isEqualTo(1600);
        assertThat(first.get("height").asInt()).isEqualTo(1129);
        assertThat(first.get("caption").asString()).isEqualTo("Living room");
        UUID listing = UUID.fromString(created.getBody().get("id").asString());
        assertThat(jdbc.queryForObject("SELECT attached_property_id FROM media_uploads WHERE id = ?", UUID.class,
                ready.get(0))).isEqualTo(listing);

        // Someone else's photo, one already on another listing, one not processed yet.
        String stranger = token(UUID.randomUUID());
        assertThat(fieldError(createListing(stranger, List.of(Map.of("mediaId", ready.get(1).toString())))))
                .isEqualTo("images[0].mediaId:media_not_owned");
        assertThat(fieldError(createListing(seller, List.of(Map.of("mediaId", ready.get(0).toString())))))
                .isEqualTo("images[0].mediaId:media_not_owned");
        // B1-W2-4: the same photo sent back as a link, however the host is spelled, is still checked for owner.
        String host = S3.endpoint().replace("http://", "");
        for (String link : List.of(S3.endpoint() + "/nivas-media/m/" + ready.get(1) + "/1600.jpg",
                "http://" + host.toUpperCase(java.util.Locale.ROOT) + "/nivas-media/m/" + ready.get(1) + "/1600.jpg",
                S3.endpoint() + "/nivas-media/./m/" + ready.get(1) + "/1600.jpg")) {
            assertThat(fieldError(createListing(stranger, List.of(Map.of("url", link))))).as(link)
                    .isEqualTo("images[0].mediaId:media_not_owned");
        }
        // ...and a lookalike host or user info is not our media host at all.
        for (String link : List.of("http://" + host.replace("localhost", "localhost.evil.example") + "/nivas-media/m/"
                + ready.get(1) + "/1600.jpg", "http://" + host + "@evil.example/nivas-media/m/" + ready.get(1)
                + "/1600.jpg", "http://user@" + host + "/nivas-media/m/" + ready.get(1) + "/1600.jpg")) {
            assertThat(fieldError(createListing(stranger, List.of(Map.of("url", link))))).as(link)
                    .isEqualTo("images[0].url:image_host_not_allowed");
        }
        UUID pending = UUID.fromString(request(seller, "image/jpeg", 5000).getBody().get("uploadId").asString());
        assertThat(fieldError(createListing(seller, List.of(Map.of("url", "https://cdn.test/a.jpg"),
                Map.of("mediaId", pending.toString()))))).isEqualTo("images[1].mediaId:media_not_ready");

        // At most 20 photos; pasted links only from allowed https hosts.
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            many.add(Map.of("url", "https://cdn.test/" + i + ".jpg"));
        }
        assertThat(fieldError(createListing(seller, many))).isEqualTo("images:too_many_images");
        assertThat(fieldError(createListing(seller, List.of(Map.of("url", "https://elsewhere.example/a.jpg")))))
                .isEqualTo("images[0].url:image_host_not_allowed");
        assertThat(fieldError(createListing(seller, List.of(Map.of("url", "http://cdn.test/a.jpg")))))
                .isEqualTo("images[0].url:image_host_not_allowed");

        // A listing whose old link predates the host rule still edits and saves (PM-1).
        jdbc.update("UPDATE property_images SET url = 'https://old-host.example/kept.jpg' "
                + "WHERE property_id = ? AND media_id IS NULL", listing);
        ResponseEntity<JsonNode> edited = http.put().uri("/api/v1/properties/{id}", listing)
                .header("Authorization", seller).body(listingBody(List.of(
                        Map.of("url", first.get("url").asString()),
                        Map.of("url", "https://old-host.example/kept.jpg"),
                        Map.of("mediaId", ready.get(1).toString()))))
                .retrieve().toEntity(JsonNode.class);
        assertThat(edited.getStatusCode()).as("%s", edited.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForList("SELECT media_id FROM property_images WHERE property_id = ? ORDER BY position",
                UUID.class, listing)).containsExactly(ready.get(0), null, ready.get(1));

        // Taking a photo off starts its 7-day clock; it is not deleted yet.
        http.put().uri("/api/v1/properties/{id}", listing).header("Authorization", seller)
                .body(listingBody(List.of(Map.of("mediaId", ready.get(1).toString())))).retrieve().toBodilessEntity();
        assertThat(jdbc.queryForObject("SELECT detached_at IS NOT NULL AND attached_property_id IS NULL "
                + "FROM media_uploads WHERE id = ?", Boolean.class, ready.get(0))).isTrue();
        cleanup.run();
        assertThat(S3.exists("nivas-media", "m/" + ready.get(0) + "/1600.jpg")).isTrue();
    }

    @Test
    void unusedUploadsAreRemovedAfterTheOrphanTtl(CapturedOutput output) throws Exception {
        String seller = token(UUID.randomUUID());
        UUID orphan = uploadAndComplete(seller, "image/jpeg", com.nivas.media.ImageProcessorTestImages.jpeg(1200, 900));
        assertThat(awaitDone(seller, orphan).get("status").asString()).isEqualTo("READY");
        assertThat(S3.exists("nivas-media", "m/" + orphan + "/640.jpg")).isTrue();
        Thread.sleep(1100); // NIVAS_MEDIA_ORPHAN_TTL is PT1S here

        assertThat(cleanup.run()).isPositive();
        assertThat(jdbc.queryForObject("SELECT status FROM media_uploads WHERE id = ?", String.class, orphan))
                .isEqualTo("DELETED");
        for (String name : List.of("320.jpg", "640.jpg", "1024.jpg", "1600.jpg", "og.jpg")) {
            assertThat(S3.exists("nivas-media", "m/" + orphan + "/" + name)).as(name).isFalse();
        }
        // A deleted upload cannot be attached any more.
        assertThat(fieldError(createListing(seller, List.of(Map.of("mediaId", orphan.toString())))))
                .isEqualTo("images[0].mediaId:media_not_ready");

        // Nothing in the logs that would let someone use storage.
        assertThat(output.getAll()).doesNotContain(ACCESS_KEY).doesNotContain(SECRET_KEY)
                .doesNotContain("X-Amz-Signature").doesNotContain("X-Amz-Credential");
    }

    // -- helpers -------------------------------------------------------------

    static String token(UUID user) {
        return TestTokens.bearer(TestTokens.user(user, Role.OWNER));
    }

    static String uploadKey(UUID id) {
        return null == id ? null : "incoming/" + ownerOf(id) + "/" + id;
    }

    static UUID ownerOf(UUID id) {
        return OWNERS.get(id);
    }

    static final Map<UUID, UUID> OWNERS = new java.util.concurrent.ConcurrentHashMap<>();

    ResponseEntity<JsonNode> request(String token, String type, long size) {
        ResponseEntity<JsonNode> response = http.post().uri("/api/v1/media/uploads").header("Authorization", token)
                .body(Map.of("contentType", type, "sizeBytes", size)).retrieve().toEntity(JsonNode.class);
        if (response.getStatusCode() == HttpStatus.CREATED) {
            UUID id = UUID.fromString(response.getBody().get("uploadId").asString());
            String url = response.getBody().get("upload").get("url").asString();
            String path = URI.create(url).getPath(); // /nivas-uploads/incoming/{owner}/{id}
            OWNERS.put(id, UUID.fromString(path.split("/")[3]));
        }
        return response;
    }

    UUID uploadAndComplete(String token, String type, byte[] bytes) throws Exception {
        ResponseEntity<JsonNode> ticket = request(token, type, bytes.length);
        assertThat(ticket.getStatusCode()).as("%s", ticket.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(put(ticket.getBody().get("upload").get("url").asString(), type, bytes)).isEqualTo(200);
        UUID id = UUID.fromString(ticket.getBody().get("uploadId").asString());
        ResponseEntity<JsonNode> completed = complete(token, id);
        assertThat(completed.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(completed.getBody().get("status").asString()).isEqualTo("QUEUED");
        return id;
    }

    int put(String url, String type, byte[] bytes) throws Exception {
        return browser.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", type)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    ResponseEntity<JsonNode> complete(String token, UUID id) {
        return http.post().uri("/api/v1/media/uploads/{id}/complete", id).header("Authorization", token).retrieve()
                .toEntity(JsonNode.class);
    }

    JsonNode awaitDone(String token, UUID id) {
        JsonNode[] last = new JsonNode[1];
        await().atMost(TIMEOUT).until(() -> {
            last[0] = http.get().uri("/api/v1/media/uploads/{id}", id).header("Authorization", token).retrieve()
                    .body(JsonNode.class);
            String status = last[0].get("status").asString();
            return "READY".equals(status) || "REJECTED".equals(status);
        });
        return last[0];
    }

    ResponseEntity<JsonNode> createListing(String token, List<Map<String, Object>> images) {
        return http.post().uri("/api/v1/properties").header("Authorization", token).body(listingBody(images))
                .retrieve().toEntity(JsonNode.class);
    }

    static String fieldError(ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode error = response.getBody().get("errors").get(0);
        return error.get("field").asString() + ":" + error.get("code").asString();
    }

    static Map<String, Object> listingBody(List<? extends Map<String, ?>> images) {
        return new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59), Map.entry("images", images)));
    }

    static byte[] resource(String name) throws java.io.IOException {
        try (var in = MediaFlowIT.class.getResourceAsStream("/media/" + name)) {
            return in.readAllBytes();
        }
    }
}
