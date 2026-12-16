package com.nivas.common.ratelimit;

import com.nivas.security.AppUserPrincipal;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Decides who a rate limit applies to.
 *
 * <p>Authenticated callers are keyed by identity so the limit follows them across
 * devices and networks. Anonymous callers fall back to IP, which is imperfect
 * behind shared NAT — but the alternative, a single global bucket, would let one
 * abusive client throttle everybody.
 */
public final class RateLimitSubject {

    /**
     * Set by the gateway, and only by the gateway, on requests from the
     * website's server-side rendering (backlog §3.8): the gateway strips any
     * client-sent copy and adds it only after a constant-time match of the
     * website's key. Services are reachable through the gateway only.
     */
    public static final String EDGE_TRUSTED_HEADER = "X-Nivas-Edge-Trusted";

    /**
     * The subject of an anonymous request from the trusted edge. {@link RateLimiter}
     * never limits it: all server-side rendering arrives from a handful of
     * addresses, and holding it to a per-IP limit would throttle every visitor
     * at once. The gateway's own shared edge bucket caps it instead.
     */
    public static final String TRUSTED_EDGE = "edge:trusted";

    private RateLimitSubject() {
    }

    /**
     * {@code u:<id>} for a signed-in caller; {@link #TRUSTED_EDGE} for an
     * anonymous GET or HEAD the gateway marked trusted; {@code ip:<address>}
     * otherwise.
     *
     * <p>Only reads are exempt (B1-W1-2): the edge key exists so the website's
     * server-side rendering is not counted against one address. A write (an
     * enquiry, a report, a view beacon) is limited per client address even
     * when it carries the marker, so a script going through the web server, or
     * holding a leaked key, gets no unlimited lane.
     */
    public static String of(AppUserPrincipal principal, HttpServletRequest request) {
        if (principal != null) {
            return "u:" + principal.getId();
        }
        if (isTrustedEdge(request) && isRead(request)) {
            return TRUSTED_EDGE;
        }
        return "ip:" + clientIp(request);
    }

    private static boolean isRead(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
    }

    /** Whether the gateway marked this request as coming from the trusted edge. */
    public static boolean isTrustedEdge(HttpServletRequest request) {
        return "true".equals(request.getHeader(EDGE_TRUSTED_HEADER));
    }

    /**
     * Trusts {@code X-Forwarded-For} because the API is expected to sit behind a
     * reverse proxy that sets it. If it is ever exposed directly, this header
     * becomes client-controlled and the limit trivially bypassable — the proxy
     * must always overwrite rather than append it.
     */
    public static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) {
            return request.getRemoteAddr();
        }
        return forwarded.split(",")[0].trim();
    }
}
