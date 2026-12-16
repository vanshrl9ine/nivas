package com.nivas.media;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * An in-process, path-style S3 stand-in for tests (DEC-40: the MinIO image
 * cannot be pulled in every environment). PUT, GET, HEAD and DELETE of objects.
 *
 * <p>Presigned requests are checked the way S3 checks them: the SigV4 query
 * signature is recomputed over the method, path, signed headers and query, and
 * the expiry is enforced. So a presigned PUT sent to another key, or with
 * another Content-Type or Content-Length than it was signed for, is refused
 * with 403, as real storage refuses it. Header-signed calls from the service's
 * own client are accepted without checking (the SDK signs those correctly).
 */
public final class FakeS3 implements AutoCloseable {

    public record StoredObject(byte[] bytes, String contentType, String cacheControl) {
    }

    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final HttpServer server;
    private final String secretKey;
    private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
    private final List<String> refused = new ArrayList<>();

    public FakeS3(String secretKey) throws IOException {
        this.secretKey = secretKey;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    public String endpoint() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public StoredObject get(String bucket, String key) {
        return objects.get(bucket + "/" + key);
    }

    public void put(String bucket, String key, byte[] bytes, String contentType) {
        objects.put(bucket + "/" + key, new StoredObject(bytes, contentType, null));
    }

    public boolean exists(String bucket, String key) {
        return objects.containsKey(bucket + "/" + key);
    }

    public synchronized List<String> refused() {
        return List.copyOf(refused);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            String object = path.startsWith("/") ? path.substring(1) : path;
            byte[] body = readBody(exchange);
            String query = exchange.getRequestURI().getRawQuery();
            if (query != null && query.contains("X-Amz-Signature=")) {
                String problem = presignProblem(exchange, path, query);
                if (problem != null) {
                    synchronized (this) {
                        refused.add(exchange.getRequestMethod() + " " + path + ": " + problem);
                    }
                    respond(exchange, 403, "<Error><Code>SignatureDoesNotMatch</Code></Error>");
                    return;
                }
            }
            switch (exchange.getRequestMethod()) {
                case "PUT" -> {
                    objects.put(object, new StoredObject(body, exchange.getRequestHeaders().getFirst("Content-Type"),
                            exchange.getRequestHeaders().getFirst("Cache-Control")));
                    exchange.getResponseHeaders().add("ETag", "\"" + HexFormat.of().formatHex(sha256(body)) + "\"");
                    exchange.sendResponseHeaders(200, -1);
                }
                case "GET", "HEAD" -> {
                    StoredObject stored = objects.get(object);
                    if (stored == null) {
                        respond(exchange, 404, "<Error><Code>NoSuchKey</Code></Error>");
                        return;
                    }
                    if (stored.contentType() != null) {
                        exchange.getResponseHeaders().add("Content-Type", stored.contentType());
                    }
                    exchange.getResponseHeaders().add("Last-Modified", "Wed, 16 Dec 2026 12:00:00 GMT");
                    exchange.getResponseHeaders().add("ETag", "\"0\"");
                    if ("HEAD".equals(exchange.getRequestMethod())) {
                        exchange.getResponseHeaders().add("Content-Length", String.valueOf(stored.bytes().length));
                        exchange.sendResponseHeaders(200, -1);
                    } else {
                        exchange.sendResponseHeaders(200, stored.bytes().length);
                        exchange.getResponseBody().write(stored.bytes());
                    }
                }
                case "DELETE" -> {
                    objects.remove(object);
                    exchange.sendResponseHeaders(204, -1);
                }
                default -> respond(exchange, 405, "<Error><Code>MethodNotAllowed</Code></Error>");
            }
        }
    }

    /** Null when the presigned request is valid; otherwise why not. */
    private String presignProblem(HttpExchange exchange, String path, String rawQuery) {
        Map<String, String> params = Arrays.stream(rawQuery.split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> pair[0], pair -> pair.length > 1 ? pair[1] : ""));
        String date = params.get("X-Amz-Date");
        String credential = decode(params.getOrDefault("X-Amz-Credential", ""));
        String signedHeaders = decode(params.getOrDefault("X-Amz-SignedHeaders", ""));
        long expires = Long.parseLong(params.getOrDefault("X-Amz-Expires", "0"));
        Instant signedAt = AMZ_DATE.parse(date, Instant::from);
        if (Instant.now().isAfter(signedAt.plusSeconds(expires))) {
            return "expired";
        }
        String canonicalQuery = Arrays.stream(rawQuery.split("&"))
                .filter(pair -> !pair.startsWith("X-Amz-Signature="))
                .sorted()
                .collect(Collectors.joining("&"));
        StringBuilder canonicalHeaders = new StringBuilder();
        for (String name : signedHeaders.split(";")) {
            String value = exchange.getRequestHeaders().getFirst(name);
            canonicalHeaders.append(name).append(':').append(value == null ? "" : value.trim()).append('\n');
        }
        String canonicalRequest = String.join("\n", exchange.getRequestMethod(), path, canonicalQuery,
                canonicalHeaders.toString(), signedHeaders, "UNSIGNED-PAYLOAD");
        String scope = credential.substring(credential.indexOf('/') + 1);
        String[] parts = scope.split("/");
        String stringToSign = String.join("\n", "AWS4-HMAC-SHA256", date, scope,
                HexFormat.of().formatHex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8))));
        byte[] key = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), parts[0]);
        key = hmac(key, parts[1]);
        key = hmac(key, parts[2]);
        key = hmac(key, parts[3]);
        String expected = HexFormat.of().formatHex(hmac(key, stringToSign));
        return expected.equals(params.get("X-Amz-Signature")) ? null : "signature does not match";
    }

    private static byte[] readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return in.readAllBytes();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/xml");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String decode(String value) {
        return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
