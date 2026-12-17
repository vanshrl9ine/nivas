package com.nivas.notification.whatsapp;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nivas.notification.caps.IndianMobile;
import com.nivas.notification.caps.SendCaps;
import com.nivas.notification.whatsapp.WhatsAppCloudClient.WhatsAppApiException;
import com.nivas.notification.whatsapp.WhatsAppProperties.ApprovedTemplate;
import com.nivas.notification.whatsapp.WhatsAppTemplates.Shape;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Sends one WhatsApp template message (BE3-20): an approved template, an Indian
 * mobile number, within the WhatsApp caps. Shared by the synchronous OTP
 * endpoint and the delivery pipeline; each maps a {@link WhatsAppRefused} to
 * its own outcome. No retry here: the pipeline retries on its schedule (except
 * when WhatsApp may already have the message), and a code is sent once inside
 * otp-service's 6 s.
 *
 * <p>Whether the recipient opted in is the caller's check (codes are sent
 * because the person asked for one on WhatsApp; everything else only with the
 * stored opt-in).
 *
 * <p>Logs carry the delivery id and template only: never the number, a value,
 * a code or the token.
 */
@Component
public class WhatsAppSender {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppSender.class);

    public enum Reason {
        /** {@code NIVAS_WHATSAPP_ENABLED} is not true, or the number id or token is missing. */
        DISABLED,
        /** No approved template is configured for this message. */
        UNREGISTERED_TEMPLATE,
        /** Not an Indian mobile number. */
        INVALID_NUMBER,
        /** Per-destination hourly or daily cap. */
        DESTINATION_LIMITED,
        /** The platform's daily WhatsApp cap. */
        PLATFORM_CAP,
        /** The API refused the request (a 4xx): retrying cannot help. */
        PROVIDER_REJECTED,
        /** The API failed or could not be reached: worth retrying later. */
        PROVIDER_FAILED,
        /** No answer in time after the request went out: it may have been sent, so it is not resent. */
        OUTCOME_UNKNOWN
    }

    public static final class WhatsAppRefused extends RuntimeException {

        private final Reason reason;
        private final Duration retryAfter;

        WhatsAppRefused(Reason reason, String message, Duration retryAfter) {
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

    private final WhatsAppProperties properties;
    private final WhatsAppCloudClient client;
    private final SendCaps caps;
    private final MeterRegistry meters;
    private final Map<String, ApprovedTemplate> approved;

    public WhatsAppSender(WhatsAppProperties properties, WhatsAppCloudClient client, WhatsAppCaps caps,
            MeterRegistry meters) {
        this.properties = properties;
        this.client = client;
        this.caps = caps;
        this.meters = meters;
        this.approved = properties.templateMap();
    }

    public boolean enabled() {
        return properties.active();
    }

    /** Whether a message of this template can go out at all (enabled and an approved template). */
    public boolean canSend(String templateId) {
        String canonical = WhatsAppTemplates.canonical(templateId);
        return enabled() && approved.containsKey(canonical) && WhatsAppTemplates.shape(canonical).isPresent();
    }

    /** @return WhatsApp's message id, or null if it named none */
    public String send(UUID deliveryId, String templateId, String address, Map<String, String> params) {
        if (!properties.active()) {
            throw new WhatsAppRefused(Reason.DISABLED, "WhatsApp is disabled", null);
        }
        String canonical = WhatsAppTemplates.canonical(templateId);
        Shape shape = WhatsAppTemplates.shape(canonical).orElse(null);
        ApprovedTemplate template = approved.get(canonical);
        if (shape == null || template == null) {
            meters.counter("whatsapp_template_unregistered_total", "template", String.valueOf(canonical))
                    .increment();
            log.error("WhatsApp template {} not sent: no approved template in NIVAS_WHATSAPP_TEMPLATES", canonical);
            throw new WhatsAppRefused(Reason.UNREGISTERED_TEMPLATE,
                    "WhatsApp template " + canonical + " is not registered", null);
        }
        String to = IndianMobile.toE164(address)
                .orElseThrow(() -> new WhatsAppRefused(Reason.INVALID_NUMBER, "Not an Indian mobile number", null));

        SendCaps.Decision decision = caps.take(to, canonical);
        switch (decision.outcome()) {
            case DESTINATION_LIMITED -> throw new WhatsAppRefused(Reason.DESTINATION_LIMITED,
                    "Too many messages to this number", decision.retryAfter());
            case PLATFORM_CAP_REACHED -> throw new WhatsAppRefused(Reason.PLATFORM_CAP,
                    "Platform WhatsApp cap reached", decision.retryAfter());
            case ALLOWED -> {
                // carry on
            }
        }

        Map<String, String> values = params == null ? Map.of() : params;
        List<String> body = shape.body().stream().map(name -> WhatsAppTemplates.clean(values.get(name))).toList();
        String button = shape.codeButton() ? WhatsAppTemplates.clean(values.get("code")) : null;
        try {
            String messageId = client.sendTemplate(to, template.name(), template.language(), body, button);
            meters.counter("nivas.whatsapp.sent", "template", canonical).increment();
            return messageId;
        } catch (WhatsAppApiException ex) {
            if (ex.notSent()) {
                // Only when nothing can have gone out (review B3-W3-4); otherwise the slot stays used.
                caps.release(to, canonical);
            }
            Reason reason = ex.retryable() ? Reason.PROVIDER_FAILED
                    : ex.notSent() ? Reason.PROVIDER_REJECTED : Reason.OUTCOME_UNKNOWN;
            meters.counter("nivas.whatsapp.failed", "reason", reason.name()).increment();
            log.warn("WhatsApp delivery {} ({}) not sent: {}", deliveryId, canonical, ex.getMessage());
            throw new WhatsAppRefused(reason, ex.getMessage(), null);
        }
    }
}
