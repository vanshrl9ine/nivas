package com.nivas.gateway;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Everything the edge does to a request before routing it.
 *
 * <ol>
 * <li><b>{@code X-Robots-Tag: noindex}</b> on every response, errors included:
 * API URLs are never search results (backlog §3.0.1).
 * <li><b>Blocks internal paths.</b> {@code /internal/**} is protected by a
 * service-token scope inside each service already; refusing it here as well
 * means a leaked user token never even reaches that check. {@code /actuator}
 * is blocked too: management endpoints, metrics included, are served on the
 * management port only; {@link EdgeHealth} answers the bare
 * {@code /actuator/health} status.
 * <li><b>Sets the client IP.</b> Services key anonymous rate limits and view
 * de-duplication on the first {@code X-Forwarded-For} entry. A client can send
 * that header itself, so whatever arrives is discarded and replaced with the
 * address this server actually saw. Behind a load balancer the production
 * profile sets {@code server.forward-headers-strategy=native} so that address
 * is the real client's, as reported by the trusted balancer.
 * <li><b>Trusted server-side rendering.</b> The website's server sends
 * {@code X-Nivas-Edge-Key}. When it equals {@code NIVAS_EDGE_TRUSTED_KEY}
 * (constant-time), the request uses one shared, larger bucket instead of the
 * per-IP one and services are told so with {@code X-Nivas-Edge-Trusted: true},
 * which lets them skip their anonymous per-IP limits. Only reads (GET and
 * HEAD) are trusted: a write through the website's server, or with a leaked
 * key, stays on the caller's per-IP limits here and in the services
 * (B1-W1-2). The one exception is a fixed list of edge-only writes
 * ({@link #EDGE_ONLY_WRITES}: the promoted-link click the website's
 * {@code /r/} handler records), which a service accepts only from the website's
 * server. With the key such a write is marked trusted, but it gets its own
 * bucket: per visitor when the website forwards the visitor's address in
 * {@code X-Nivas-Client-Ip} (which then becomes the request's client IP), and
 * one small global bucket otherwise, so neither the web server's address nor a
 * leaked key can exhaust it (DEC-88). The key never leaves the
 * gateway, a client's own {@code X-Nivas-Edge-Trusted} is always dropped, and
 * a wrong key is simply untrusted: no error, never logged.
 * <li><b>Request id.</b> Kept if the client sent a sane one, minted otherwise,
 * echoed in the response: the handle a user quotes in a bug report.
 * <li><b>Coarse rate limit</b> per client IP (or the trusted bucket), a fixed
 * window in Redis. It is a flood guard, not policy, so it fails open: Redis
 * being down must not take the whole API down with it.
 * </ol>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class EdgeFilter extends OncePerRequestFilter {

    static final String REQUEST_ID = "X-Request-Id";
    static final String FORWARDED_FOR = "X-Forwarded-For";
    static final String EDGE_KEY = "X-Nivas-Edge-Key";
    static final String EDGE_TRUSTED = "X-Nivas-Edge-Trusted";
    static final String ROBOTS = "X-Robots-Tag";
    /** The visitor's address, as the website's server saw it; honoured only with the right edge key. */
    static final String CLIENT_IP = "X-Nivas-Client-Ip";

    /**
     * Writes only the website's server makes, as {@code METHOD path}: the edge key
     * marks them trusted although they are not reads (DEC-88). Fixed in code, so a
     * configuration change cannot widen it.
     */
    static final java.util.Set<String> EDGE_ONLY_WRITES = java.util.Set.of(
            "POST /api/v1/analytics/promotion-clicks");

    /** An IPv4 address, or an IPv6 one (hex groups and colons, maybe an IPv4 tail). */
    private static final java.util.regex.Pattern IP_LITERAL =
            java.util.regex.Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}|(?=.*:)[0-9A-Fa-f:.]{2,45}");
    private static final Logger log = LoggerFactory.getLogger(EdgeFilter.class);

    private final EdgeProperties properties;
    private final StringRedisTemplate redis;
    private final byte[] trustedKeyDigest;

    public EdgeFilter(EdgeProperties properties, StringRedisTemplate redis) {
        this.properties = properties;
        this.redis = redis;
        this.trustedKeyDigest = properties.trustedLaneEnabled() ? sha256(properties.trustedKey()) : null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(ROBOTS, "noindex");

        String path = normalise(request.getRequestURI());
        if (isBlocked(path)) {
            EdgeProblems.write(response, HttpStatus.NOT_FOUND, "not_found", "No such endpoint");
            return;
        }

        String clientIp = request.getRemoteAddr();
        String requestId = sanitiseRequestId(request.getHeader(REQUEST_ID));
        response.setHeader(REQUEST_ID, requestId);
        boolean keyed = isTrusted(request.getHeader(EDGE_KEY));
        boolean edgeOnlyWrite = keyed && isEdgeOnlyWrite(request.getMethod(), path);
        boolean trusted = keyed && (isRead(request.getMethod()) || edgeOnlyWrite);

        boolean allowed;
        if (path.startsWith("/actuator")) {
            allowed = true;
        } else if (edgeOnlyWrite) {
            String visitor = visitorIp(request.getHeader(CLIENT_IP));
            if (visitor != null) {
                clientIp = visitor;
            }
            allowed = withinClickLimit(visitor);
        } else {
            allowed = withinLimit(trusted ? null : clientIp);
        }
        if (!allowed) {
            response.setHeader("Retry-After", String.valueOf(properties.window().toSeconds()));
            EdgeProblems.write(response, HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                    "Too many requests; slow down");
            return;
        }

        chain.doFilter(new EdgeRequest(request, clientIp, requestId, trusted), response);
    }

    static boolean isRead(String method) {
        return "GET".equals(method) || "HEAD".equals(method);
    }

    static boolean isEdgeOnlyWrite(String method, String normalisedPath) {
        return EDGE_ONLY_WRITES.contains(method + " " + normalisedPath);
    }

    /** The forwarded visitor address if it is a plain IP literal, else null. */
    static String visitorIp(String forwarded) {
        if (forwarded == null) {
            return null;
        }
        String ip = forwarded.trim();
        return IP_LITERAL.matcher(ip).matches() ? ip : null;
    }

    /**
     * The path as a router would see it: path parameters ({@code ;jsessionid=…})
     * dropped, repeated slashes collapsed, {@code .} and {@code ..} resolved, so
     * {@code //internal/x} or {@code /api/../internal/x} cannot slip past the
     * block list (B1-W1-8).
     */
    static String normalise(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String path = rawPath.replaceAll(";[^/]*", "").replaceAll("/{2,}", "/");
        try {
            String normalised = new java.net.URI(null, null, path, null).normalize().getRawPath();
            if (normalised == null) {
                return "/";
            }
            normalised = normalised.startsWith("/") ? normalised : "/" + normalised;
            // Dot-dot above the root stays above the root (as a server resolves it).
            while (normalised.startsWith("/../")) {
                normalised = normalised.substring(3);
            }
            return normalised.equals("/..") ? "/" : normalised;
        } catch (java.net.URISyntaxException e) {
            return path;
        }
    }

    boolean isBlocked(String rawPath) {
        String path = normalise(rawPath);
        // The public port answers only the bare health status (EdgeHealth);
        // metrics and every other management endpoint are on the management
        // port, and a service's /actuator is never routed in the first place.
        if (path.equals("/actuator/health")) {
            return false;
        }
        return properties.blockedPrefixes().stream()
                .anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    /** Constant-time: both sides are hashed first, so even the key's length does not leak. */
    boolean isTrusted(String presentedKey) {
        if (trustedKeyDigest == null || presentedKey == null || presentedKey.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(trustedKeyDigest, sha256(presentedKey.trim()));
    }

    /** @param clientIp the caller's address, or {@code null} for the shared trusted bucket */
    boolean withinLimit(String clientIp) {
        long window = properties.window().toSeconds();
        long bucket = Instant.now().getEpochSecond() / window;
        String key = clientIp == null ? "gateway:rl:edge-trusted:" + bucket : "gateway:rl:" + clientIp + ":" + bucket;
        int permits = clientIp == null ? properties.trustedPermitsPerWindow() : properties.permitsPerWindow();
        return count(key, permits);
    }

    private boolean count(String key, int permits) {
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, properties.window().plusSeconds(1));
            }
            return count == null || count <= permits;
        } catch (RuntimeException e) {
            log.debug("Edge rate limit unavailable, failing open: {}", e.toString());
            return true;
        }
    }

    /**
     * The edge-only write bucket (DEC-88): per forwarded visitor, or one global
     * bucket for every click without a visitor address. Fails open like
     * {@link #withinLimit}.
     */
    boolean withinClickLimit(String visitorIp) {
        long window = properties.window().toSeconds();
        long bucket = Instant.now().getEpochSecond() / window;
        String key = visitorIp == null ? "gateway:rl:edge-write:all:" + bucket
                : "gateway:rl:edge-write:" + visitorIp + ":" + bucket;
        int permits = visitorIp == null ? properties.clickPermitsGlobal() : properties.clickPermitsPerClient();
        return count(key, permits);
    }

    static String sanitiseRequestId(String incoming) {
        // Accept a caller's id only if it is short and boring: it ends up in logs.
        if (incoming != null && incoming.length() <= 64 && incoming.matches("[A-Za-z0-9._-]+")) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    /**
     * Replaces client-supplied forwarding headers with what the edge observed,
     * removes the edge key, and sets the trusted marker only when the edge
     * decided so.
     */
    static final class EdgeRequest extends HttpServletRequestWrapper {

        private final String clientIp;
        private final String requestId;
        private final boolean trusted;

        EdgeRequest(HttpServletRequest request, String clientIp, String requestId, boolean trusted) {
            super(request);
            this.clientIp = clientIp;
            this.requestId = requestId;
            this.trusted = trusted;
        }

        @Override
        public String getHeader(String name) {
            if (FORWARDED_FOR.equalsIgnoreCase(name)) {
                return clientIp;
            }
            if (REQUEST_ID.equalsIgnoreCase(name)) {
                return requestId;
            }
            if (EDGE_TRUSTED.equalsIgnoreCase(name)) {
                return trusted ? "true" : null;
            }
            if (isRemoved(name)) {
                return null;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (isReplaced(name) || isRemoved(name)) {
                String single = getHeader(name);
                return single == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(single));
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> names = Collections.list(super.getHeaderNames()).stream()
                    .filter(n -> !isRemoved(n) && !isReplaced(n))
                    .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
            names.add(FORWARDED_FOR);
            names.add(REQUEST_ID);
            if (trusted) {
                names.add(EDGE_TRUSTED);
            }
            return Collections.enumeration(names);
        }

        private static boolean isReplaced(String name) {
            return FORWARDED_FOR.equalsIgnoreCase(name) || REQUEST_ID.equalsIgnoreCase(name)
                    || EDGE_TRUSTED.equalsIgnoreCase(name);
        }

        /** Headers a client could use to spoof its address, and the edge key itself. */
        private static boolean isRemoved(String name) {
            String n = name.toLowerCase(Locale.ROOT);
            return n.equals("forwarded") || n.equals("x-real-ip") || n.equals("x-forwarded-host")
                    || n.equals("x-forwarded-proto") || n.equals("x-forwarded-port")
                    || n.equals("x-nivas-edge-key") || n.equals("x-nivas-client-ip");
        }
    }
}
