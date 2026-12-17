package com.nivas.otp;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Issues and checks one-time codes. Knows nothing about users or sessions.
 *
 * <p>What it does differently from the usual "store the code in a cache" sketch:
 * <ul>
 *   <li>Codes come from {@link SecureRandom}. A general-purpose PRNG's output can
 *       be predicted from a few samples.</li>
 *   <li>Only an HMAC of the code is stored, keyed by a pepper held outside Redis
 *       and bound to the purpose and address.</li>
 *   <li>Cooldown, quotas and attempt counting are each one atomic Lua script, so
 *       concurrent requests cannot race past a limit.</li>
 *   <li>The caller cannot choose the lifetime or the attempt budget.</li>
 * </ul>
 */
@Service
public class OtpService {

    private static final Logger log = LoggerFactory.getLogger(OtpService.class);
    private static final String PREFIX = "nivas:otp:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redis;
    private final KafkaTemplate<String, String> kafka;
    private final EventCodec codec;
    private final OtpProperties properties;
    private final SecretKeySpec pepper;
    private final DefaultRedisScript<List> issueScript;
    private final DefaultRedisScript<List> verifyScript;
    private final DefaultRedisScript<List> unissueScript;
    private final MeterRegistry meters;
    private final NotificationClient notifications;

    public OtpService(StringRedisTemplate redis, KafkaTemplate<String, String> kafka, EventCodec codec,
            OtpProperties properties, MeterRegistry meters, NotificationClient notifications) {
        this.notifications = notifications;
        this.redis = redis;
        this.kafka = kafka;
        this.codec = codec;
        this.properties = properties;
        this.meters = meters;
        this.pepper = new SecretKeySpec(properties.pepper().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.issueScript = script("redis/otp-issue.lua");
        this.verifyScript = script("redis/otp-verify.lua");
        this.unissueScript = script("redis/otp-unissue.lua");
    }

    public Issued issue(OtpPurpose purpose, String address, String channel) {
        // Locale.ROOT: with the JVM default, a host set to e.g. mr-IN or ar-EG
        // formats the code in that script's digits, which no caller can send back.
        String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        String codeKey = codeKey(purpose, address);
        String cooldownKey = PREFIX + "cooldown:" + purpose + ":" + address;
        List<String> keys = List.of(codeKey, cooldownKey, PREFIX + "quota:h:" + address, PREFIX + "quota:d:" + address);
        String digest = digest(purpose, address, code);

        List<?> result = redis.execute(issueScript, keys,
                digest,
                Long.toString(properties.codeTtl().toSeconds()),
                Long.toString(properties.cooldown().toSeconds()),
                Integer.toString(properties.hourlyLimit()),
                Integer.toString(properties.dailyLimit()));

        if (result == null || toLong(result.get(0)) != 1L) {
            String reason = result == null ? "unknown" : String.valueOf(result.get(1));
            long retryAfter = result == null ? 30 : toLong(result.get(2));
            meters.counter("nivas.otp.refused", "reason", reason).increment();
            throw new RateLimitExceededException(
                    "Too many codes requested. Try again in %d seconds.".formatted(retryAfter),
                    Duration.ofSeconds(retryAfter));
        }

        // The code and the limits are reserved first, in one atomic step, and
        // given back if the code does not go out. Net effect: only a code that
        // was sent is stored and counted (backlog §3.17.1), and two concurrent
        // requests still cannot both pass the cooldown.
        try {
            deliver(purpose, address, channel, code);
        } catch (NotificationClient.Refused refused) {
            redis.execute(unissueScript, keys, digest);
            meters.counter("nivas.otp.refused", "reason", refused.destinationLimited() ? "destination_limited"
                    : refused.channelUnavailable() ? "channel_unavailable" : "sms_unavailable").increment();
            if (refused.channelUnavailable()) {
                throw new ChannelUnavailableException();
            }
            if (refused.destinationLimited()) {
                throw new RateLimitExceededException(
                        "Too many messages to this number. Try again in %d seconds.".formatted(
                                Math.max(1, refused.retryAfter().toSeconds())),
                        refused.retryAfter());
            }
            log.warn("OTP for {} not sent: {}", purpose, refused.getMessage());
            throw new SmsUnavailableException();
        } catch (RuntimeException ex) {
            // Compensate: a code nobody received must not sit there blocking a
            // retry behind the cooldown, nor use up a place in the quota.
            redis.execute(unissueScript, keys, digest);
            log.error("Could not hand OTP for {} to notification delivery", purpose, ex);
            throw new ServiceUnavailableException("The code could not be sent. Try again shortly.");
        }

        meters.counter("nivas.otp.issued", "purpose", purpose.name()).increment();
        return new Issued(properties.cooldown().toSeconds(), properties.codeTtl().toSeconds());
    }

    public Verification verify(OtpPurpose purpose, String address, String code) {
        List<?> result = redis.execute(verifyScript, List.of(codeKey(purpose, address)),
                digest(purpose, address, code), Integer.toString(properties.maxAttempts()));

        long outcome = result == null ? -1 : toLong(result.get(0));
        long remaining = result == null ? 0 : toLong(result.get(1));
        meters.counter("nivas.otp.verified", "outcome", outcome == 1 ? "ok" : outcome == 0 ? "wrong" : "missing")
                .increment();
        return new Verification(outcome == 1, (int) remaining);
    }

    /**
     * SMS (the default) and WhatsApp (BE3-20) go synchronously through
     * notification-service, which answers only once the provider has the
     * message, or 400 channel_unavailable while WhatsApp is off. EMAIL keeps the
     * asynchronous Kafka path: an email provider's answer says nothing about
     * arrival anyway.
     */
    private void deliver(OtpPurpose purpose, String address, String channel, String code) {
        String resolved = channel == null || channel.isBlank() ? "SMS" : channel.trim().toUpperCase(Locale.ROOT);
        // No address in the key: the delivery log has the address already.
        String dedupeKey = "otp:" + purpose + ":" + UUID.randomUUID();
        if ("SMS".equals(resolved) || "WHATSAPP".equals(resolved)) {
            notifications.sendOtp(purpose, resolved, address, code, dedupeKey, properties.codeTtl().toMinutes());
            return;
        }
        NotificationRequested request = new NotificationRequested(dedupeKey, template(purpose), null, address,
                resolved,
                Map.of("code", code, "expiresInMinutes", Long.toString(properties.codeTtl().toMinutes())));
        // Sent synchronously: there is no database to put an outbox in, and the
        // caller has to know now whether the code is on its way.
        try {
            kafka.send(Topics.NOTIFICATION, address,
                    codec.write(codec.envelope(EventTypes.NOTIFICATION_REQUESTED, address, 0, request)))
                    .get(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The notification template for a purpose (backlog §3.17.4): otp.sign_in, otp.verify_phone, otp.lead_contact. */
    static String template(OtpPurpose purpose) {
        return "otp." + NotificationClient.wireName(purpose).toLowerCase(Locale.ROOT);
    }

    String digest(OtpPurpose purpose, String address, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(pepper);
            byte[] out = mac.doFinal((purpose + "|" + address + "|" + code).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(out);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String codeKey(OtpPurpose purpose, String address) {
        return PREFIX + "code:" + purpose + ":" + address;
    }

    private static DefaultRedisScript<List> script(String path) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(List.class);
        return script;
    }

    private static long toLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }

    public record Issued(long resendAfterSeconds, long expiresInSeconds) {
    }

    public record Verification(boolean verified, int attemptsRemaining) {
    }
}
