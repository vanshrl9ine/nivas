package com.nivas.platform;

import java.util.List;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import com.nivas.common.ratelimit.RateLimiter;

/** The distributed rate limiter, for services that have Redis. */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnClass(StringRedisTemplate.class)
public class NivasRedisAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(name = "rateLimitScript")
    @SuppressWarnings("rawtypes")
    RedisScript<List> rateLimitScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/sliding-window-rate-limit.lua"));
        script.setResultType(List.class);
        return script;
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(StringRedisTemplate.class)
    @SuppressWarnings("rawtypes")
    RateLimiter rateLimiter(StringRedisTemplate redis, RedisScript<List> rateLimitScript) {
        return new RateLimiter(redis, rateLimitScript);
    }
}
