package com.nivas.notification.caps;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Cost and abuse guards for a paid channel to a phone number (SMS, WhatsApp),
 * on top of otp-service's own limits: a per-destination hourly and daily limit,
 * counted separately for codes and for everything else (DEC-105), and a
 * platform-wide daily cap, of which only sign-in codes may use the last fifth
 * (review B3-W1-9).
 *
 * <p>Each channel counts on its own keys ({@code nivas:<channel>:cap:...}).
 * Destinations appear in Redis keys only as a hash. If Redis is down the caps
 * fail open (logged): a cost guard must not take sign-in down with it.
 */
public class SendCaps {

    private static final Logger log = LoggerFactory.getLogger(SendCaps.class);

    /** The template that may use the whole platform cap. */
    public static final String SIGN_IN_TEMPLATE = "otp.sign_in";

    /** Share of the platform cap that messages other than sign-in codes may use. */
    public static final double NON_SIGN_IN_SHARE = 0.8;

    public enum Outcome {
        ALLOWED,
        DESTINATION_LIMITED,
        PLATFORM_CAP_REACHED
    }

    public record Decision(Outcome outcome, Duration retryAfter) {
        public static final Decision ALLOWED = new Decision(Outcome.ALLOWED, Duration.ZERO);
    }

    /** Per destination per hour and per rolling day; the platform's daily cap. */
    public record Limits(int perDestinationHourly, int perDestinationDaily, int dailyCap) {
    }

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final String channel;
    private final String prefix;
    private final Limits limits;
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> take = script("redis/sms-cap.lua");
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> release = script("redis/sms-cap-release.lua");

    /** @param channel lower-case channel name, part of the keys and the metric names */
    protected SendCaps(StringRedisTemplate redis, MeterRegistry meters, String channel, Limits limits) {
        this.redis = redis;
        this.meters = meters;
        this.channel = channel.toLowerCase(Locale.ROOT);
        this.prefix = "nivas:" + this.channel + ":cap:";
        this.limits = limits;
    }

    /**
     * Takes one message. Sign-in codes may use the whole platform cap; everything
     * else stops at {@value #NON_SIGN_IN_SHARE} of it, so a flood of password
     * resets or alerts cannot stop people signing in for the rest of the day.
     */
    public Decision take(String toE164, String templateId) {
        int cap = limits.dailyCap();
        int platformLimit = SIGN_IN_TEMPLATE.equals(templateId) ? cap : (int) Math.floor(cap * NON_SIGN_IN_SHARE);
        try {
            List<?> result = redis.execute(take, keys(toE164, templateId),
                    Integer.toString(limits.perDestinationHourly()),
                    Integer.toString(limits.perDestinationDaily()),
                    Integer.toString(platformLimit));
            if (result == null || toLong(result.get(0)) == 1L) {
                return Decision.ALLOWED;
            }
            String reason = String.valueOf(result.get(1));
            Duration retryAfter = Duration.ofSeconds(toLong(result.get(2)));
            if ("platform_daily".equals(reason)) {
                // The alert hook (tech-design §A5.2): a reached cap means real users stop getting codes.
                meters.counter(channel + "_daily_cap_reached").increment();
                log.error("Platform {} cap of {} a day reached; refused until the window moves", channel,
                        limits.dailyCap());
                return new Decision(Outcome.PLATFORM_CAP_REACHED, retryAfter);
            }
            meters.counter(channel + "_destination_limited_total", "window", reason).increment();
            return new Decision(Outcome.DESTINATION_LIMITED, retryAfter);
        } catch (RuntimeException ex) {
            log.warn("{} caps unavailable; allowing the send", channel, ex);
            return Decision.ALLOWED;
        }
    }

    /** Gives back a send of {@code templateId} the provider never accepted. */
    public void release(String toE164, String templateId) {
        try {
            redis.execute(release, keys(toE164, templateId));
        } catch (RuntimeException ex) {
            log.warn("Could not give back a {} cap slot", channel, ex);
        }
    }

    /**
     * Review B3-W3-3 (DEC-105): codes count on their own per-number keys
     * ({@code h:otp:<hash>}, {@code d:otp:<hash>}), everything else (lead
     * alerts, notices) on the original ones, so a busy seller's alerts can
     * never use up the number's allowance for sign-in codes. The platform cap
     * is shared, with its reserve for sign-in codes.
     */
    private List<String> keys(String toE164, String templateId) {
        String destination = (isCode(templateId) ? "otp:" : "") + sha256(toE164);
        return List.of(prefix + "h:" + destination, prefix + "d:" + destination, prefix + "platform");
    }

    /** One-time codes and password-reset codes: what people need to get into their account. */
    public static boolean isCode(String templateId) {
        return templateId != null && (templateId.startsWith("otp.") || templateId.startsWith("auth.password_reset"));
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
