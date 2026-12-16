package com.nivas.notification.sms;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;
import com.nivas.notification.sms.SmsGateway.Kind;
import com.nivas.notification.sms.SmsGateway.SmsGatewayException;
import com.nivas.notification.sms.SmsGateway.SmsRequest;
import com.nivas.notification.sms.SmsGateway.SmsResult;
import com.nivas.notification.sms.SmsTemplates.SmsTemplate;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Sends one SMS the DLT way (tech-design §A5.2): the registered text for the
 * template, its DLT template id, an Indian mobile number, within the caps, with
 * one retry after a quick provider failure.
 *
 * <p>Shared by the synchronous OTP endpoint and the asynchronous delivery
 * pipeline; each maps a {@link SmsRefused} to its own outcome.
 *
 * <p>Logs carry the delivery id and template only: never the number, the text,
 * a code or a provider credential.
 */
@Component
public class SmsSender {

    private static final Logger log = LoggerFactory.getLogger(SmsSender.class);

    /** Why an SMS was not sent. */
    public enum Reason {
        /** SMS counts as disabled here (T-10). */
        DISABLED,
        /** No registered text, or (with a real provider) no DLT template id. */
        UNREGISTERED_TEMPLATE,
        /** Not an Indian mobile number. */
        INVALID_NUMBER,
        /** Per-destination hourly or daily cap. */
        DESTINATION_LIMITED,
        /** {@code NIVAS_SMS_DAILY_CAP} reached. */
        PLATFORM_CAP,
        /** The provider refused the request outright (a 4xx): retrying cannot help. */
        PROVIDER_REJECTED,
        /** The provider failed or did not answer, after the retry. */
        PROVIDER_FAILED
    }

    public static final class SmsRefused extends RuntimeException {

        private final Reason reason;
        private final Duration retryAfter;

        SmsRefused(Reason reason, String message, Duration retryAfter) {
            super(message);
            this.reason = reason;
            this.retryAfter = retryAfter;
        }

        public Reason reason() {
            return reason;
        }

        public Duration retryAfter() {
            return retryAfter;
        }
    }

    private final SmsGateway gateway;
    private final SmsProperties properties;
    private final SmsCaps caps;
    private final SignedTokens tokens;
    private final MeterRegistry meters;
    private final Map<String, String> dltIds;

    public SmsSender(SmsGateway gateway, SmsProperties properties, SmsCaps caps, SignedTokens tokens,
            MeterRegistry meters) {
        this.gateway = gateway;
        this.properties = properties;
        this.caps = caps;
        this.tokens = tokens;
        this.meters = meters;
        this.dltIds = properties.dltTemplateIdMap();
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public SmsResult send(UUID deliveryId, String templateId, String address, Map<String, String> params,
            Kind kind) {
        if (!properties.enabled()) {
            throw new SmsRefused(Reason.DISABLED, "SMS is disabled in this environment", null);
        }
        String canonical = SmsTemplates.canonical(templateId);
        SmsTemplate template = SmsTemplates.find(canonical).orElseThrow(() -> unregistered(templateId,
                "no registered SMS text"));
        String dltTemplateId = dltIds.get(canonical);
        if (dltTemplateId == null && !properties.loggingProvider()) {
            // Sending text the operator never registered gets the sender id blocked.
            throw unregistered(canonical, "no DLT template id in NIVAS_SMS_DLT_TEMPLATE_IDS");
        }
        String to = normaliseIndianMobile(address);

        SmsCaps.Decision decision = caps.take(to, canonical);
        switch (decision.outcome()) {
            case DESTINATION_LIMITED -> throw new SmsRefused(Reason.DESTINATION_LIMITED,
                    "Too many messages to this number", decision.retryAfter());
            case PLATFORM_CAP_REACHED -> throw new SmsRefused(Reason.PLATFORM_CAP,
                    "Platform SMS cap reached", decision.retryAfter());
            case ALLOWED -> {
                // carry on
            }
        }

        SmsRequest request = new SmsRequest(deliveryId, to, properties.senderId(), properties.dltEntityId(),
                dltTemplateId, SmsTemplates.render(template, params), SmsTemplates.renderMasked(template, params),
                kind, callbackUrl(deliveryId));
        try {
            SmsResult result = sendWithOneRetry(request);
            meters.counter("nivas.sms.sent", "provider", gateway.name(), "kind", kind.name()).increment();
            return result;
        } catch (SmsRefused refused) {
            caps.release(to);
            meters.counter("nivas.sms.failed", "provider", gateway.name(), "reason", refused.reason().name())
                    .increment();
            throw refused;
        }
    }

    private SmsResult sendWithOneRetry(SmsRequest request) {
        long started = System.nanoTime();
        try {
            return gateway.send(request);
        } catch (SmsGatewayException first) {
            if (!first.retryable()) {
                log.warn("SMS delivery {} refused by the provider: {}", request.deliveryId(), first.getMessage());
                throw new SmsRefused(Reason.PROVIDER_REJECTED, first.getMessage(), null);
            }
            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
            Duration perAttempt = properties.connectTimeout().plus(properties.readTimeout());
            if (elapsed.plus(properties.retryBackoff()).plus(perAttempt).compareTo(properties.sendBudget()) > 0) {
                // A retry could not finish before the caller (otp-service, 6 s) gives up.
                log.warn("SMS delivery {} failed and there is no time to retry: {}", request.deliveryId(),
                        first.getMessage());
                throw new SmsRefused(Reason.PROVIDER_FAILED, first.getMessage(), null);
            }
            log.warn("SMS delivery {} failed, retrying once in {}: {}", request.deliveryId(),
                    properties.retryBackoff(), first.getMessage());
            sleep(properties.retryBackoff());
            try {
                return gateway.send(request);
            } catch (SmsGatewayException second) {
                log.warn("SMS delivery {} failed again: {}", request.deliveryId(), second.getMessage());
                throw new SmsRefused(second.retryable() ? Reason.PROVIDER_FAILED : Reason.PROVIDER_REJECTED,
                        second.getMessage(), null);
            }
        }
    }

    private SmsRefused unregistered(String templateId, String why) {
        meters.counter("sms_template_unregistered_total", "template", String.valueOf(templateId)).increment();
        log.error("SMS template {} not sent: {}", templateId, why);
        return new SmsRefused(Reason.UNREGISTERED_TEMPLATE, "SMS template " + templateId + " is not registered",
                null);
    }

    /**
     * {@code StatusCallback = {API}/api/v1/notifications/sms/status?t=…}: vendors
     * do not sign their callbacks, so the URL carries our signature instead.
     */
    private String callbackUrl(UUID deliveryId) {
        String base = properties.callbackBaseUrl();
        if (base == null || base.isBlank()) {
            return null;
        }
        String token = tokens.sign(SignedTokens.SMS_CALLBACK, Map.of("d", deliveryId.toString()),
                SignedTokens.SMS_CALLBACK_TTL);
        return base.replaceAll("/+$", "") + SmsStatusController.PATH + "?t=" + token;
    }

    /**
     * {@code +91} and ten digits starting 6-9, from any common spelling
     * ("98765 43210", "09876543210", "+91-98765-43210"). Anything else cannot be
     * sent by an Indian DLT route at all.
     */
    static String normaliseIndianMobile(String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        String digits = trimmed.replaceAll("[^0-9]", "").replaceFirst("^0+", "");
        // With a '+' the country code is written out; only without one may ten digits be local.
        if (digits.length() == 10 && !trimmed.startsWith("+")) {
            digits = "91" + digits;
        }
        if (!digits.matches("91[6-9][0-9]{9}")) {
            throw new SmsRefused(Reason.INVALID_NUMBER, "Not an Indian mobile number", null);
        }
        return "+" + digits;
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new SmsRefused(Reason.PROVIDER_FAILED, "Interrupted before the retry", null);
        }
    }
}
