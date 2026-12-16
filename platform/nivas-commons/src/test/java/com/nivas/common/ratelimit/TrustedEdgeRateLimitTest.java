package com.nivas.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;

import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.contracts.identity.Role;
import com.nivas.security.AppUserPrincipal;

/**
 * BE1-07: anonymous per-IP limits do not apply to requests the gateway marked
 * {@code X-Nivas-Edge-Trusted: true}; everything else is limited as before.
 */
class TrustedEdgeRateLimitTest {

    @Test
    void subjectIsTheTrustedEdgeOnlyForAnAnonymousMarkedRequest() {
        MockHttpServletRequest marked = new MockHttpServletRequest("GET", "/api/v1/search");
        marked.addHeader("X-Nivas-Edge-Trusted", "true");
        marked.addHeader("X-Forwarded-For", "10.1.2.3");
        assertThat(RateLimitSubject.of(null, marked)).isEqualTo(RateLimitSubject.TRUSTED_EDGE);

        UUID id = UUID.randomUUID();
        AppUserPrincipal user = new AppUserPrincipal(id, "a@example.com", null, Role.SEEKER, true);
        assertThat(RateLimitSubject.of(user, marked)).isEqualTo("u:" + id);

        MockHttpServletRequest plain = new MockHttpServletRequest();
        plain.addHeader("X-Forwarded-For", "10.1.2.3");
        assertThat(RateLimitSubject.of(null, plain)).isEqualTo("ip:10.1.2.3");

        MockHttpServletRequest other = new MockHttpServletRequest();
        other.addHeader("X-Nivas-Edge-Trusted", "yes");
        other.setRemoteAddr("10.9.9.9");
        assertThat(RateLimitSubject.of(null, other)).isEqualTo("ip:10.9.9.9");
    }

    /** B1-W1-2: a marked write is keyed on the client address and limited like any other. */
    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void aTrustedEdgeWriteIsStillLimitedPerAddress() {
        for (String method : new String[] { "POST", "PUT", "PATCH", "DELETE" }) {
            MockHttpServletRequest write = new MockHttpServletRequest(method, "/api/v1/properties/x/leads");
            write.addHeader("X-Nivas-Edge-Trusted", "true");
            write.addHeader("X-Forwarded-For", "10.1.2.3");
            assertThat(RateLimitSubject.of(null, write)).as(method).isEqualTo("ip:10.1.2.3");
        }
        MockHttpServletRequest head = new MockHttpServletRequest("HEAD", "/api/v1/search");
        head.addHeader("X-Nivas-Edge-Trusted", "true");
        assertThat(RateLimitSubject.of(null, head)).isEqualTo(RateLimitSubject.TRUSTED_EDGE);

        // The enquiry endpoint keys its limit this way, so the sixth in the window is refused.
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(1L, 4L, 0L), List.of(1L, 3L, 0L), List.of(1L, 2L, 0L), List.of(1L, 1L, 0L),
                        List.of(1L, 0L, 0L), List.of(0L, 0L, 3_000_000L));
        RateLimiter limiter = new RateLimiter(redis, mock(RedisScript.class));
        MockHttpServletRequest enquiry = new MockHttpServletRequest("POST", "/api/v1/properties/x/leads");
        enquiry.addHeader("X-Nivas-Edge-Trusted", "true");
        enquiry.addHeader("X-Forwarded-For", "10.1.2.3");
        String subject = RateLimitSubject.of(null, enquiry);
        for (int i = 0; i < 5; i++) {
            limiter.consume("lead", subject, 5, Duration.ofHours(1));
        }
        assertThatThrownBy(() -> limiter.consume("lead", subject, 5, Duration.ofHours(1)))
                .isInstanceOf(RateLimitExceededException.class);
        verify(redis, org.mockito.Mockito.times(6)).execute(any(RedisScript.class), anyList(),
                any(Object[].class));
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void trustedEdgeIsNeverLimitedAndNeverTouchesRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RateLimiter limiter = new RateLimiter(redis, mock(RedisScript.class));
        for (int i = 0; i < 100; i++) {
            limiter.consume("search", RateLimitSubject.TRUSTED_EDGE, 60, Duration.ofMinutes(1));
        }
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void anIpSubjectIsStillLimited() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(0L, 0L, 30_000L));
        RateLimiter limiter = new RateLimiter(redis, mock(RedisScript.class));
        assertThatThrownBy(() -> limiter.consume("search", "ip:10.1.2.3", 60, Duration.ofMinutes(1)))
                .isInstanceOf(RateLimitExceededException.class);
    }
}
