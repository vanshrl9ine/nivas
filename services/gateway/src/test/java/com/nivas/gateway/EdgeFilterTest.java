package com.nivas.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

/** The edge decisions that need no server: trusted-key matching and the blocked paths. */
class EdgeFilterTest {

    private static EdgeFilter filter(String trustedKey) {
        return new EdgeFilter(new EdgeProperties(null, null, null, null, trustedKey, null, null, null),
                mock(StringRedisTemplate.class));
    }

    @Test
    void unsetKeyTurnsTheTrustedLaneOff() {
        for (String unset : new String[] { null, "", "   " }) {
            EdgeFilter filter = filter(unset);
            assertThat(filter.isTrusted("")).isFalse();
            assertThat(filter.isTrusted("anything")).isFalse();
            assertThat(filter.isTrusted(null)).isFalse();
        }
    }

    @Test
    void onlyTheExactKeyIsTrusted() {
        EdgeFilter filter = filter("s3cret-edge-key-0123456789");
        assertThat(filter.isTrusted("s3cret-edge-key-0123456789")).isTrue();
        assertThat(filter.isTrusted("s3cret-edge-key-012345678")).isFalse();
        assertThat(filter.isTrusted("s3cret-edge-key-01234567890")).isFalse();
        assertThat(filter.isTrusted("S3CRET-EDGE-KEY-0123456789")).isFalse();
        assertThat(filter.isTrusted(null)).isFalse();
        assertThat(filter.isTrusted("")).isFalse();
    }

    @Test
    void propertiesNeverPrintTheKey() {
        EdgeProperties properties = new EdgeProperties(null, null, null, List.of(), "s3cret-edge-key", null, null,
                null);
        assertThat(properties.toString()).doesNotContain("s3cret").contains("trustedKey=set");
        assertThat(properties.trustedPermitsPerWindow()).isEqualTo(30_000);
    }

    @Test
    void managementPathsAreBlockedExceptTheBareHealthStatus() {
        EdgeFilter filter = filter(null);
        assertThat(filter.isBlocked("/actuator/health")).isFalse();
        assertThat(filter.isBlocked("/actuator/prometheus")).isTrue();
        assertThat(filter.isBlocked("/actuator/health/liveness")).isTrue();
        assertThat(filter.isBlocked("/actuator")).isTrue();
        assertThat(filter.isBlocked("/internal/places")).isTrue();
        assertThat(filter.isBlocked("/api/v1/search")).isFalse();
        assertThat(filter.isBlocked("/internalish")).isFalse();
    }

    @Test
    void pathsAreNormalisedBeforeTheBlockList() {
        assertThat(EdgeFilter.normalise("//internal//places")).isEqualTo("/internal/places");
        assertThat(EdgeFilter.normalise("/api/v1/../../internal/places")).isEqualTo("/internal/places");
        assertThat(EdgeFilter.normalise("/internal;jsessionid=1/places")).isEqualTo("/internal/places");
        assertThat(EdgeFilter.normalise("/../../internal/x")).isEqualTo("/internal/x");
        assertThat(EdgeFilter.normalise("")).isEqualTo("/");
        EdgeFilter filter = filter(null);
        assertThat(filter.isBlocked("/api/./../internal/places")).isTrue();
        assertThat(filter.isBlocked("/actuator/health;x")).isFalse();
        assertThat(filter.isBlocked("/api/v1/search")).isFalse();
    }

    @Test
    void onlyReadsAreTrusted() {
        assertThat(EdgeFilter.isRead("GET")).isTrue();
        assertThat(EdgeFilter.isRead("HEAD")).isTrue();
        for (String write : new String[] { "POST", "PUT", "PATCH", "DELETE", "OPTIONS" }) {
            assertThat(EdgeFilter.isRead(write)).as(write).isFalse();
        }
    }

    @Test
    void onlyTheListedWritesAreEdgeOnly() {
        assertThat(EdgeFilter.isEdgeOnlyWrite("POST", "/api/v1/analytics/promotion-clicks")).isTrue();
        assertThat(EdgeFilter.isEdgeOnlyWrite("PUT", "/api/v1/analytics/promotion-clicks")).isFalse();
        assertThat(EdgeFilter.isEdgeOnlyWrite("POST", "/api/v1/analytics/promotion-events")).isFalse();
        assertThat(EdgeFilter.isEdgeOnlyWrite("POST", "/api/v1/properties/x/leads")).isFalse();
        assertThat(EdgeFilter.isEdgeOnlyWrite("POST", "/api/v1/analytics/promotion-clicks/x")).isFalse();
    }

    @Test
    void onlyAPlainAddressIsTakenAsTheVisitor() {
        assertThat(EdgeFilter.visitorIp("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(EdgeFilter.visitorIp(" 2001:db8::1 ")).isEqualTo("2001:db8::1");
        assertThat(EdgeFilter.visitorIp("::ffff:203.0.113.7")).isEqualTo("::ffff:203.0.113.7");
        for (String bad : new String[] { null, "", "cafe.bad", "203.0.113.7, 10.0.0.1", "evil:key*",
                "203.0.113.7:80x", "a".repeat(50) }) {
            assertThat(EdgeFilter.visitorIp(bad)).as(String.valueOf(bad)).isNull();
        }
    }

    @Test
    void clickLimitsHaveConservativeDefaults() {
        EdgeProperties properties = new EdgeProperties(null, null, null, null, "k", null, null, null);
        assertThat(properties.clickPermitsPerClient()).isEqualTo(30);
        assertThat(properties.clickPermitsGlobal()).isEqualTo(300);
    }
}
