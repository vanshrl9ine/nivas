package com.nivas.platform;

import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import com.nivas.cache.CacheValueSerializers;
import com.nivas.cache.NivasCacheProperties;

/**
 * Redis-backed {@code @Cacheable} for services that have Redis, with per-cache
 * TTLs from {@link NivasCacheProperties}.
 *
 * <p>Keys are prefixed with the application name: services share one Redis in
 * development, and two services both caching "localities" must not read each
 * other's entries.
 */
@AutoConfiguration(
        beforeName = "org.springframework.boot.cache.autoconfigure.CacheAutoConfiguration",
        afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnClass(RedisCacheManager.class)
@ConditionalOnBean(RedisConnectionFactory.class)
@EnableCaching
@EnableConfigurationProperties(NivasCacheProperties.class)
public class NivasCacheAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(name = "cacheValueSerializer")
    GenericJacksonJsonRedisSerializer cacheValueSerializer() {
        return CacheValueSerializers.json();
    }

    @Bean
    @ConditionalOnMissingBean(org.springframework.cache.CacheManager.class)
    RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory,
            GenericJacksonJsonRedisSerializer cacheValueSerializer, NivasCacheProperties properties,
            org.springframework.core.env.Environment env) {
        String app = env.getProperty("spring.application.name", "nivas");
        RedisCacheConfiguration base = RedisCacheConfiguration.defaultCacheConfig()
                .serializeKeysWith(RedisSerializationContext.SerializationPair
                        .fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair
                        .fromSerializer(cacheValueSerializer))
                // A cached null would pin a 404 for the whole TTL — exactly wrong
                // for a listing about to be published.
                .disableCachingNullValues()
                .prefixCacheNameWith(app + ":cache:");

        Map<String, RedisCacheConfiguration> perCache = new HashMap<>();
        properties.ttls().forEach((name, ttl) -> perCache.put(name, base.entryTtl(ttl)));

        return RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(base.entryTtl(properties.defaultTtl()))
                .withInitialCacheConfigurations(perCache)
                // Evict after commit: evicting mid-transaction lets a concurrent
                // read repopulate the cache from pre-commit state.
                .transactionAware()
                .build();
    }
}
