package com.nivas.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import jakarta.servlet.http.HttpServletRequest;

/**
 * A stable, non-identifying key for an anonymous visitor: a short hash of the
 * client's own viewer id when it sends one, otherwise of client address and
 * user agent, never the id or address itself.
 *
 * <p>listing-service writes view events under this key and engagement-service
 * reads "recently viewed" back under it, so both must derive it identically —
 * which is why it lives here and nowhere else. 8 bytes of SHA-256 is ample to
 * tell visitors apart within the windows it is used for, and keeps Redis keys
 * small. The client address is the first X-Forwarded-For entry, which the
 * gateway sets from the connection it actually saw.
 */
public final class AnonymousViewerKey {

    /**
     * A random id the client keeps for itself (the web app stores one in
     * localStorage). Preferred over address and browser, which everyone behind
     * one NAT on the same browser build shares, so they saw each other's
     * "recently viewed" trail (PM-20). Hashed like the fallback, so the key
     * never carries the id itself.
     */
    public static final String VIEWER_ID_HEADER = "X-Viewer-Id";

    private static final java.util.regex.Pattern UUID_FORMAT = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private AnonymousViewerKey() {
    }

    public static String of(HttpServletRequest request) {
        String viewerId = request.getHeader(VIEWER_ID_HEADER);
        if (viewerId != null && UUID_FORMAT.matcher(viewerId.trim()).matches()) {
            return "a:" + shortHash("viewer|" + viewerId.trim().toLowerCase(java.util.Locale.ROOT));
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        String ip = forwarded == null || forwarded.isBlank()
                ? request.getRemoteAddr()
                : forwarded.split(",")[0].trim();
        String agent = request.getHeader("User-Agent");
        return "a:" + shortHash(ip + "|" + (agent == null ? "" : agent));
    }

    private static String shortHash(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required but unavailable", ex);
        }
    }
}
