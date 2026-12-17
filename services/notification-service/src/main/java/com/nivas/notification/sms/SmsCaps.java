package com.nivas.notification.sms;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.nivas.notification.caps.SendCaps;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The SMS caps: at most 5 per destination per hour and 10 per day (codes and
 * everything else each have their own allowance, DEC-105), and
 * {@code NIVAS_SMS_DAILY_CAP} (2000) across the platform per day, the last
 * fifth of it kept for sign-in codes. The logic is {@link SendCaps}, shared
 * with WhatsApp (BE3-20); the keys stay {@code nivas:sms:cap:...}.
 */
@Component
public class SmsCaps extends SendCaps {

    public SmsCaps(StringRedisTemplate redis, SmsProperties properties, MeterRegistry meters) {
        super(redis, meters, "sms", new Limits(properties.perDestinationHourly(), properties.perDestinationDaily(),
                properties.dailyCap()));
    }
}
