package com.nivas.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** PM-20: people behind one NAT, on the same browser build, must not share a "recently viewed" trail. */
class AnonymousViewerKeyTest {

    private static String sha256Prefix(String value) throws Exception {
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(hash, 0, 8);
    }

    private static MockHttpServletRequest request(String viewerId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-For", "203.0.113.7");
        request.addHeader("User-Agent", "Mozilla/5.0 (iPhone)");
        if (viewerId != null) {
            request.addHeader(AnonymousViewerKey.VIEWER_ID_HEADER, viewerId);
        }
        return request;
    }

    @Test
    @DisplayName("same address and browser, different viewer ids: different keys")
    void viewerIdSeparatesVisitors() {
        String first = AnonymousViewerKey.of(request("2f1c6a5e-8f43-4d55-9d3e-0b8d6a3e1f11"));
        String second = AnonymousViewerKey.of(request("7a9b0c1d-2e3f-4a5b-8c6d-7e8f9a0b1c2d"));

        assertThat(first).isNotEqualTo(second).startsWith("a:");
        assertThat(AnonymousViewerKey.of(request("2f1c6a5e-8f43-4d55-9d3e-0b8d6a3e1f11"))).isEqualTo(first);
        assertThat(first).doesNotContain("2f1c6a5e");
    }

    @Test
    @DisplayName("no viewer id, or one that is not a UUID: the address-and-browser key, as before")
    void withoutAValidViewerIdNothingChanges() throws Exception {
        String legacy = AnonymousViewerKey.of(request(null));

        // Unchanged from before viewer ids: existing trails in Redis stay reachable.
        assertThat(legacy).isEqualTo("a:" + sha256Prefix("203.0.113.7|Mozilla/5.0 (iPhone)"));
        assertThat(AnonymousViewerKey.of(request("not-a-uuid"))).isEqualTo(legacy);
        assertThat(AnonymousViewerKey.of(request(""))).isEqualTo(legacy);
        assertThat(AnonymousViewerKey.of(request("2f1c6a5e-8f43-4d55-9d3e-0b8d6a3e1f11"))).isNotEqualTo(legacy);
    }
}
