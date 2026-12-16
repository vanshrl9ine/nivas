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
     * anonymous request the gateway marked trusted; {@code ip:<address>} otherwise.
     */
    public static String of(AppUserPrincipal principal, HttpServletRequest request) {
        if (principal != null) {
            return "u:" + principal.getId();
        }
        if (isTrustedEdge(request)) {
            return TRUSTED_EDGE;
        }
        return "ip:" + clientIp(request);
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
