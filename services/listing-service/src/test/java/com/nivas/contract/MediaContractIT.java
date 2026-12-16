package com.nivas.contract;

import static com.nivas.contract.SeoContractIT.JSON;
import static com.nivas.contract.SeoContractIT.assertProblem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;

/**
 * Launch contract for photo uploads (backlog §3.13 Media, BE1-14; QA1-E, written red first).
 *
 * <p>Object storage is a tiny in-process S3 stand-in (path-style PUT/GET/HEAD/DELETE, copy), so the test needs no
 * MinIO image and never touches the shared stack. Configuration goes through the §3.18 variable names.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
@ExtendWith(SeoContractIT.Pending.class)
class MediaContractIT {

    static final FakeS3 S3 = FakeS3.start();

    @DynamicPropertySource
    static void media(DynamicPropertyRegistry r) {
        r.add("NIVAS_MEDIA_UPLOADS_ENABLED", () -> "true");
        r.add("NIVAS_MEDIA_S3_ENDPOINT", S3::endpoint);
        r.add("NIVAS_MEDIA_S3_REGION", () -> "ap-south-1");
        r.add("NIVAS_MEDIA_S3_PATH_STYLE", () -> "true");
        r.add("NIVAS_MEDIA_S3_ACCESS_KEY", () -> "dev-only-media-access");
        r.add("NIVAS_MEDIA_S3_SECRET_KEY", () -> "dev-only-media-secret");
        r.add("NIVAS_MEDIA_BUCKET_UPLOADS", () -> "nivas-uploads");
        r.add("NIVAS_MEDIA_BUCKET_PUBLIC", () -> "nivas-media");
        r.add("NIVAS_MEDIA_BASE_URL", () -> S3.endpoint() + "/nivas-media");
    }

    @AfterAll
    static void stopS3() {
        S3.server.stop(0);
    }

    @LocalServerPort
    int port;

    RestClient http;
    String seller;
    String otherSeller;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        seller = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.OWNER));
        otherSeller = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.AGENT));
    }

    /** UAT-185: the public config tells the web what it may upload. */
    @Test
    void configIsPublicAndCacheable() {
        ResponseEntity<String> r = http.get().uri("/api/v1/media/config").retrieve().toEntity(String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        JsonNode c = JSON.readTree(r.getBody());
        assertThat(c.get("enabled").asBoolean()).isTrue();
        assertThat(c.get("maxBytes").asLong()).isEqualTo(10_485_760L);
        assertThat(c.get("minWidth").asInt()).isEqualTo(800);
        assertThat(c.get("minHeight").asInt()).isEqualTo(600);
        assertThat(c.get("maxPerListing").asInt()).isEqualTo(20);
        assertThat(c.get("types").toString()).contains("image/jpeg", "image/png", "image/webp").doesNotContain("heic");
        assertThat(r.getHeaders().getCacheControl()).contains("public", "max-age=300");
    }

    /** UAT-186: a presigned PUT bound to the declared type, expiring in five minutes; anonymous callers refused. */
    @Test
    void presignIsBoundAndShortLived() {
        Instant before = Instant.now();
        ResponseEntity<String> r = presign(seller, "image/jpeg", 250_000);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(201);
        JsonNode b = JSON.readTree(r.getBody());
        assertThat(b.get("uploadId").asString()).isNotBlank();
        assertThat(b.get("upload").get("method").asString()).isEqualTo("PUT");
        assertThat(b.get("upload").get("url").asString()).startsWith(S3.endpoint()).contains("nivas-uploads");
        assertThat(b.get("upload").get("headers").get("Content-Type").asString()).isEqualTo("image/jpeg");
        Instant expires = Instant.parse(b.get("expiresAt").asString());
        assertThat(expires).isBetween(before.plusSeconds(240), before.plusSeconds(330));
        assertThat(r.getBody()).doesNotContain("dev-only-media-secret");

        assertThat(http.post().uri("/api/v1/media/uploads").body(Map.of("contentType", "image/jpeg", "sizeBytes", 1000))
                .retrieve().toEntity(String.class).getStatusCode().value()).isEqualTo(401);
    }

    /** UAT-187: size and type limits are enforced before anything is signed. */
    @Test
    void limitsAreEnforcedUpFront() {
        assertProblem(presign(seller, "image/jpeg", 11L * 1024 * 1024), 400, "file_too_large");
        assertProblem(presign(seller, "image/heic", 200_000), 400, "unsupported_type");
        assertProblem(presign(seller, "application/pdf", 200_000), 400, "unsupported_type");
    }

    /** Completing an upload that never reached storage is a conflict; someone else's upload is not found. */
    @Test
    void completeChecksStorageAndOwnership() {
        String id = JSON.readTree(presign(seller, "image/jpeg", 250_000).getBody()).get("uploadId").asString();
        assertProblem(complete(seller, id), 409, "upload_missing");
        assertThat(complete(otherSeller, id).getStatusCode().value()).isEqualTo(404);
        assertThat(http.get().uri("/api/v1/media/uploads/{id}", id).header("Authorization", otherSeller)
                .retrieve().toEntity(String.class).getStatusCode().value()).isEqualTo(404);
        JsonNode status = http.get().uri("/api/v1/media/uploads/{id}", id).header("Authorization", seller)
                .retrieve().body(JsonNode.class);
        assertThat(status.get("status").asString()).isEqualTo("PENDING");
    }

    /** UAT-188: the declared type is not trusted; the bytes are sniffed and a mismatch is rejected. */
    @Test
    void contentIsSniffedNotTrusted() throws Exception {
        JsonNode p = JSON.readTree(presign(seller, "image/jpeg", 64).getBody());
        put(p, "this is not a jpeg at all, just text".getBytes());
        assertThat(complete(seller, p.get("uploadId").asString()).getStatusCode().value()).isEqualTo(202);
        JsonNode done = awaitTerminal(p.get("uploadId").asString());
        assertThat(done.get("status").asString()).isEqualTo("REJECTED");
        assertThat(done.get("reason").asString()).isEqualTo("unsupported_type");
    }

    /** UAT-188: an image below 800x600 is rejected as too small. */
    @Test
    void smallImagesAreRejected() throws Exception {
        byte[] jpeg = jpeg(640, 480);
        JsonNode p = JSON.readTree(presign(seller, "image/jpeg", jpeg.length).getBody());
        put(p, jpeg);
        complete(seller, p.get("uploadId").asString());
        JsonNode done = awaitTerminal(p.get("uploadId").asString());
        assertThat(done.get("status").asString()).isEqualTo("REJECTED");
        assertThat(done.get("reason").asString()).isEqualTo("too_small");
    }

    /** UAT-186: a real photo becomes READY with every derivative under the public base URL. */
    @Test
    void aRealPhotoBecomesReadyWithDerivatives() throws Exception {
        byte[] jpeg = jpeg(1600, 1200);
        JsonNode p = JSON.readTree(presign(seller, "image/jpeg", jpeg.length).getBody());
        put(p, jpeg);
        String id = p.get("uploadId").asString();
        ResponseEntity<String> c = complete(seller, id);
        assertThat(c.getStatusCode().value()).isEqualTo(202);
        assertThat(JSON.readTree(c.getBody()).get("status").asString()).isEqualTo("QUEUED");
        JsonNode done = awaitTerminal(id);
        assertThat(done.get("status").asString()).as(done.toString()).isEqualTo("READY");
        assertThat(done.get("width").asInt()).isEqualTo(1600);
        assertThat(done.get("height").asInt()).isEqualTo(1200);
        String base = S3.endpoint() + "/nivas-media";
        assertThat(done.get("image").get("url").asString()).startsWith(base).endsWith("/1600.jpg");
        for (String w : new String[] { "320", "640", "1024", "1600" }) {
            assertThat(done.get("image").get("srcset").get(w).asString()).startsWith(base);
        }
        assertThat(done.get("image").get("og").asString()).startsWith(base).endsWith("/og.jpg");
        assertThat(S3.objects.keySet()).anyMatch(k -> k.startsWith("/nivas-media/") && k.endsWith("/og.jpg"));
    }

    // ------------------------------------------------------------------------------------------ helpers

    private ResponseEntity<String> presign(String token, String type, long size) {
        return http.post().uri("/api/v1/media/uploads").header("Authorization", token)
                .body(Map.of("contentType", type, "sizeBytes", size)).retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> complete(String token, String id) {
        return http.post().uri("/api/v1/media/uploads/{id}/complete", id).header("Authorization", token)
                .retrieve().toEntity(String.class);
    }

    private JsonNode awaitTerminal(String id) {
        return await().atMost(Duration.ofSeconds(30)).until(
                () -> http.get().uri("/api/v1/media/uploads/{id}", id).header("Authorization", seller)
                        .retrieve().body(JsonNode.class),
                s -> s != null && s.has("status") && Map.of("READY", 1, "REJECTED", 1).containsKey(s.get("status").asString()));
    }

    /** Uploads the bytes the way the browser does: straight to storage with the signed URL and headers. */
    private static void put(JsonNode presigned, byte[] body) throws Exception {
        JsonNode upload = presigned.get("upload");
        var req = HttpRequest.newBuilder(URI.create(upload.get("url").asString()))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        for (var h : upload.get("headers").properties()) {
            req.header(h.getKey(), h.getValue().asString());
        }
        int status = HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        assertThat(status).isEqualTo(200);
    }

    static byte[] jpeg(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(0x2a6f97));
        g.fillRect(0, 0, w, h);
        g.setColor(Color.WHITE);
        g.fillOval(w / 4, h / 4, w / 2, h / 2);
        g.dispose();
        var out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    /** Path-style S3 stand-in: objects keyed by "/bucket/key"; signatures are not checked. */
    static final class FakeS3 {
        final HttpServer server;
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final Map<String, String> types = new ConcurrentHashMap<>();

        private FakeS3(HttpServer server) {
            this.server = server;
        }

        static FakeS3 start() {
            try {
                HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                FakeS3 f = new FakeS3(s);
                s.createContext("/", f::handle);
                s.start();
                return f;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
            String key = ex.getRequestURI().getPath();
            byte[] body = ex.getRequestBody().readAllBytes();
            switch (ex.getRequestMethod()) {
                case "PUT" -> {
                    String copy = ex.getRequestHeaders().getFirst("x-amz-copy-source");
                    byte[] data = copy == null ? body : objects.get("/" + copy.replaceFirst("^/", ""));
                    objects.put(key, data == null ? new byte[0] : data);
                    String type = ex.getRequestHeaders().getFirst("Content-Type");
                    types.put(key, type == null ? "application/octet-stream" : type);
                    ex.getResponseHeaders().add("ETag", "\"" + Integer.toHexString(java.util.Arrays.hashCode(objects.get(key))) + "\"");
                    byte[] out = copy == null ? new byte[0]
                            : "<CopyObjectResult><ETag>\"x\"</ETag></CopyObjectResult>".getBytes();
                    ex.sendResponseHeaders(200, out.length == 0 ? -1 : out.length);
                    if (out.length > 0) {
                        ex.getResponseBody().write(out);
                    }
                }
                case "GET", "HEAD" -> {
                    byte[] data = objects.get(key);
                    if (data == null) {
                        byte[] err = "<Error><Code>NoSuchKey</Code></Error>".getBytes();
                        ex.getResponseHeaders().add("Content-Type", "application/xml");
                        ex.sendResponseHeaders(404, "HEAD".equals(ex.getRequestMethod()) ? -1 : err.length);
                        if (!"HEAD".equals(ex.getRequestMethod())) {
                            ex.getResponseBody().write(err);
                        }
                    } else {
                        ex.getResponseHeaders().add("Content-Type", types.getOrDefault(key, "application/octet-stream"));
                        ex.getResponseHeaders().add("ETag", "\"" + Integer.toHexString(java.util.Arrays.hashCode(data)) + "\"");
                        if ("HEAD".equals(ex.getRequestMethod())) {
                            ex.getResponseHeaders().add("Content-Length", String.valueOf(data.length));
                            ex.sendResponseHeaders(200, -1);
                        } else {
                            ex.sendResponseHeaders(200, data.length);
                            ex.getResponseBody().write(data);
                        }
                    }
                }
                case "DELETE" -> {
                    objects.remove(key);
                    ex.sendResponseHeaders(204, -1);
                }
                default -> ex.sendResponseHeaders(405, -1);
            }
            ex.close();
        }
    }
}
