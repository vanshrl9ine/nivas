package com.nivas.notification.whatsapp;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.nivas.notification.caps.SendCaps;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The SMS caps, counted separately for WhatsApp ({@code nivas:whatsapp:cap:...}):
 * per destination per hour and day, and a platform daily cap of which only
 * sign-in codes may use the last fifth.
 */
@Component
public class WhatsAppCaps extends SendCaps {

    public WhatsAppCaps(StringRedisTemplate redis, WhatsAppProperties properties, MeterRegistry meters) {
        super(redis, meters, "whatsapp", new Limits(properties.perDestinationHourly(),
                properties.perDestinationDaily(), properties.dailyCap()));
    }
}
