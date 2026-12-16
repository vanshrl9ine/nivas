package com.nivas.gateway;

import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
 * <li><b>Blocks internal paths.</b> {@code /internal/**} is protected by a
 * service-token scope inside each service already; refusing it here as well
 * means a leaked user token never even reaches that check.
 * <li><b>Sets the client IP.</b> Services key anonymous rate limits and view
 * de-duplication on the first {@code X-Forwarded-For} entry. A client can send
 * that header itself, so whatever arrives is discarded and replaced with the
 * address this server actually saw. Behind a load balancer, set
 * {@code server.forward-headers-strategy=native} so that address is the real
 * client's, as reported by the trusted balancer.
 * <li><b>Request id.</b> Kept if the client sent a sane one, minted otherwise,
 * echoed in the response: the handle a user quotes in a bug report.
 * <li><b>Coarse rate limit</b> per client IP, a fixed window in Redis. It is a
 * flood guard, not policy, so it fails open: Redis being down must not take
 * the whole API down with it.
 * </ol>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class EdgeFilter extends OncePerRequestFilter {

    static final String REQUEST_ID = "X-Request-Id";
    static final String FORWARDED_FOR = "X-Forwarded-For";
    private static final Logger log = LoggerFactory.getLogger(EdgeFilter.class);

    private final EdgeProperties properties;
    private final StringRedisTemplate redis;

    public EdgeFilter(EdgeProperties properties, StringRedisTemplate redis) {
        this.properties = properties;
        this.redis = redis;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (isBlocked(path)) {
            problem(response, HttpStatus.NOT_FOUND, "not_found", "No such endpoint");
            return;
        }

        String clientIp = request.getRemoteAddr();
        String requestId = sanitiseRequestId(request.getHeader(REQUEST_ID));
        response.setHeader(REQUEST_ID, requestId);

        if (!path.startsWith("/actuator") && !withinLimit(clientIp)) {
            response.setHeader("Retry-After", String.valueOf(properties.window().toSeconds()));
            problem(response, HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many requests; slow down");
            return;
        }

        chain.doFilter(new EdgeRequest(request, clientIp, requestId), response);
    }

    boolean isBlocked(String path) {
        // Management endpoints of the gateway itself stay reachable for probes;
        // a service's /actuator is never routed in the first place.
        if (path.startsWith("/actuator/health") || path.equals("/actuator/prometheus")) {
            return false;
        }
        return properties.blockedPrefixes().stream()
                .anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    boolean withinLimit(String clientIp) {
        long window = properties.window().toSeconds();
        long bucket = Instant.now().getEpochSecond() / window;
        String key = "gateway:rl:" + clientIp + ":" + bucket;
        try {
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, properties.window().plusSeconds(1));
            }
            return count == null || count <= properties.permitsPerWindow();
        } catch (RuntimeException e) {
            log.debug("Edge rate limit unavailable, failing open: {}", e.toString());
            return true;
        }
    }

    static String sanitiseRequestId(String incoming) {
        // Accept a caller's id only if it is short and boring: it ends up in logs.
        if (incoming != null && incoming.length() <= 64 && incoming.matches("[A-Za-z0-9._-]+")) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }

    private static void problem(HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + status.getReasonPhrase()
                + "\",\"status\":" + status.value() + ",\"code\":\"" + code + "\",\"detail\":\"" + detail + "\"}");
    }

    /** Replaces client-supplied forwarding headers with what the edge observed. */
    static final class EdgeRequest extends HttpServletRequestWrapper {

        private final String clientIp;
        private final String requestId;

        EdgeRequest(HttpServletRequest request, String clientIp, String requestId) {
            super(request);
            this.clientIp = clientIp;
            this.requestId = requestId;
        }

        @Override
        public String getHeader(String name) {
            if (FORWARDED_FOR.equalsIgnoreCase(name)) {
                return clientIp;
            }
            if (REQUEST_ID.equalsIgnoreCase(name)) {
                return requestId;
            }
            if (isSpoofable(name)) {
                return null;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            String single = getHeader(name);
            if (FORWARDED_FOR.equalsIgnoreCase(name) || REQUEST_ID.equalsIgnoreCase(name) || isSpoofable(name)) {
                return single == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(single));
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> names = Collections.list(super.getHeaderNames()).stream()
                    .filter(n -> !isSpoofable(n) && !FORWARDED_FOR.equalsIgnoreCase(n)
                            && !REQUEST_ID.equalsIgnoreCase(n))
                    .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
            names.add(FORWARDED_FOR);
            names.add(REQUEST_ID);
            return Collections.enumeration(names);
        }

        private static boolean isSpoofable(String name) {
            String n = name.toLowerCase(java.util.Locale.ROOT);
            return n.equals("forwarded") || n.equals("x-real-ip") || n.equals("x-forwarded-host")
                    || n.equals("x-forwarded-proto") || n.equals("x-forwarded-port");
        }
    }
}
