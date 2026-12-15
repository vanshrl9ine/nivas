package com.nivas.cache;

import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;

import com.fasterxml.jackson.annotation.JsonTypeInfo;

import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;

/**
 * The JSON serializer for cached values, moved here unchanged from the monolith
 * so every service caches the same way. The comments record two bugs this
 * configuration exists to avoid; {@code CacheSerializerRoundTripTest} pins it.
 */
public final class CacheValueSerializers {

    private CacheValueSerializers() {
    }

    /**
     * JSON rather than JDK serialisation: entries stay readable from
     * {@code redis-cli}, and a shifted {@code serialVersionUID} cannot poison the
     * cache across a deploy. Built on its own mapper, not the HTTP one, because
     * a cache value has to round-trip back into the exact object it came from.
     */
    public static GenericJacksonJsonRedisSerializer json() {
        // Only our own types (plus JDK value types) may be named in a type id,
        // so a tampered entry cannot name an arbitrary class as a gadget.
        PolymorphicTypeValidator validator = BasicPolymorphicTypeValidator.builder()
                .allowIfBaseType(Object.class)
                .allowIfSubType("com.nivas.")
                .allowIfSubType("java.util.")
                .allowIfSubType("java.time.")
                .allowIfSubType("java.math.")
                .allowIfSubType("java.lang.")
                .build();

        return GenericJacksonJsonRedisSerializer.builder()
                .customize(mapper -> mapper.activateDefaultTyping(
                        validator,
                        // NON_FINAL_AND_RECORDS, not NON_FINAL: every DTO is a
                        // record, records are final, and NON_FINAL writes no type
                        // id for them — so nothing could be read back. It fails
                        // only on a cache *hit*: the first request works, the
                        // second one 500s.
                        DefaultTyping.NON_FINAL_AND_RECORDS,
                        JsonTypeInfo.As.PROPERTY))
                // Write with Object as the declared root type. Otherwise the
                // writer declares the runtime class (List.of(...) is final, so no
                // type id) while the reader targets Object, which needs one:
                //   wrote: ["Bengaluru","Mumbai"]
                //   read : Could not resolve type id 'Bengaluru'
                .writer((mapper, value) -> mapper.writerFor(Object.class).writeValueAsBytes(value))
                .build();
    }
}
