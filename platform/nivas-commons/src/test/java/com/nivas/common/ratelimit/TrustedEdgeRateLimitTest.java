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
        MockHttpServletRequest marked = new MockHttpServletRequest();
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
