package com.nivas.notification.sms;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Cost and abuse guards on every SMS, on top of otp-service's own limits:
 * at most 5 per destination per hour and 10 per day, and
 * {@code NIVAS_SMS_DAILY_CAP} (2000) across the platform per day.
 *
 * <p>Destinations appear in Redis keys only as a hash. If Redis is down the
 * caps fail open (logged): a cost guard must not take sign-in down with it.
 */
@Component
public class SmsCaps {

    private static final Logger log = LoggerFactory.getLogger(SmsCaps.class);
    private static final String PREFIX = "nivas:sms:cap:";

    public enum Outcome {
        ALLOWED,
        DESTINATION_LIMITED,
        PLATFORM_CAP_REACHED
    }

    public record Decision(Outcome outcome, Duration retryAfter) {
        static final Decision ALLOWED = new Decision(Outcome.ALLOWED, Duration.ZERO);
    }

    private final StringRedisTemplate redis;
    private final SmsProperties properties;
    private final MeterRegistry meters;
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> take = script("redis/sms-cap.lua");
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> release = script("redis/sms-cap-release.lua");

    public SmsCaps(StringRedisTemplate redis, SmsProperties properties, MeterRegistry meters) {
        this.redis = redis;
        this.properties = properties;
        this.meters = meters;
    }

    /** Share of the platform cap that messages other than sign-in codes may use (review B3-W1-9). */
    static final double NON_SIGN_IN_SHARE = 0.8;

    /**
     * Takes one SMS. Sign-in codes may use the whole platform cap; everything
     * else stops at {@value #NON_SIGN_IN_SHARE} of it, so a flood of password
     * resets or alerts cannot stop people signing in for the rest of the day.
     */
    public Decision take(String toE164, String templateId) {
        int cap = properties.dailyCap();
        int platformLimit = SmsTemplates.SIGN_IN.equals(templateId) ? cap
                : (int) Math.floor(cap * NON_SIGN_IN_SHARE);
        try {
            List<?> result = redis.execute(take, keys(toE164),
                    Integer.toString(properties.perDestinationHourly()),
                    Integer.toString(properties.perDestinationDaily()),
                    Integer.toString(platformLimit));
            if (result == null || toLong(result.get(0)) == 1L) {
                return Decision.ALLOWED;
            }
            String reason = String.valueOf(result.get(1));
            Duration retryAfter = Duration.ofSeconds(toLong(result.get(2)));
            if ("platform_daily".equals(reason)) {
                // The alert hook (tech-design §A5.2): a reached cap means real users stop getting codes.
                meters.counter("sms_daily_cap_reached").increment();
                log.error("Platform SMS cap of {} a day reached; SMS refused until the window moves",
                        properties.dailyCap());
                return new Decision(Outcome.PLATFORM_CAP_REACHED, retryAfter);
            }
            meters.counter("sms_destination_limited_total", "window", reason).increment();
            return new Decision(Outcome.DESTINATION_LIMITED, retryAfter);
        } catch (RuntimeException ex) {
            log.warn("SMS caps unavailable; allowing the send", ex);
            return Decision.ALLOWED;
        }
    }

    /** Gives back a send the provider never accepted. */
    public void release(String toE164) {
        try {
            redis.execute(release, keys(toE164));
        } catch (RuntimeException ex) {
            log.warn("Could not give back an SMS cap slot", ex);
        }
    }

    private static List<String> keys(String toE164) {
        String destination = sha256(toE164);
        return List.of(PREFIX + "h:" + destination, PREFIX + "d:" + destination, PREFIX + "platform");
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @SuppressWarnings("rawtypes")
    private static DefaultRedisScript<List> script(String path) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(List.class);
        return script;
    }

    private static long toLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }
}
