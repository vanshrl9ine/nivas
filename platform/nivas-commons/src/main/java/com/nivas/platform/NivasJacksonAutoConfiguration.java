package com.nivas.platform;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;

import tools.jackson.databind.DeserializationFeature;

/**
 * JSON defaults shared by HTTP bodies and event payloads (the event codec uses
 * the application mapper).
 *
 * <p>Jackson 3 changed {@code FAIL_ON_NULL_FOR_PRIMITIVES} to true. With it, a
 * request that simply omits {@code "priceNegotiable"} is rejected outright, and
 * an event from an older producer that lacks a new boolean field cannot be read
 * at all and goes to the dead-letter topic. Treating a missing primitive as its
 * default keeps both forward-compatible, which is what adding a field to a
 * versioned contract relies on.
 */
@AutoConfiguration(beforeName = "org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration")
public class NivasJacksonAutoConfiguration {

    @Bean
    JsonMapperBuilderCustomizer nivasJsonDefaults() {
        return builder -> builder.disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }
}
