package com.nivas.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import jakarta.servlet.http.HttpServletRequest;

/**
 * A stable, non-identifying key for an anonymous visitor: a short hash of
 * client address and user agent, never the address itself.
 *
 * <p>listing-service writes view events under this key and engagement-service
 * reads "recently viewed" back under it, so both must derive it identically —
 * which is why it lives here and nowhere else. 8 bytes of SHA-256 is ample to
 * tell visitors apart within the windows it is used for, and keeps Redis keys
 * small. The client address is the first X-Forwarded-For entry, which the
 * gateway sets from the connection it actually saw.
 */
public final class AnonymousViewerKey {

    private AnonymousViewerKey() {
    }

    public static String of(HttpServletRequest request) {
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
