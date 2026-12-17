package com.nivas.notification.internal;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeliveryDispatcher;
import com.nivas.notification.delivery.DeliveryLog;
import com.nivas.notification.sms.SmsGateway.Kind;
import com.nivas.notification.sms.SmsGateway.SmsResult;
import com.nivas.notification.sms.SmsSender;
import com.nivas.notification.sms.SmsSender.SmsRefused;
import com.nivas.notification.whatsapp.WhatsAppSender;
import com.nivas.notification.whatsapp.WhatsAppSender.WhatsAppRefused;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * {@code POST /internal/notifications/otp} (backlog §3.17.1): otp-service hands
 * over a code and learns, before it answers its own caller, whether the code
 * actually went out.
 *
 * <pre>
 * 202 sent | 503 {"code":"sms_unavailable"} | 429 {"code":"destination_limited"} + Retry-After
 * 400 {"code":"channel_unavailable"}   (WHATSAPP while it is off, or with no approved template)
 * </pre>
 *
 * <p>An SMS or WhatsApp code is sent synchronously (WhatsApp: one attempt,
 * within its own caps, BE3-20); an SMS (one provider retry inside, the whole within
 * the 5 s send budget, under otp-service's 6 s timeout). An EMAIL code is
 * queued like any other email and the answer is 202 once it is recorded.
 *
 * <p>Every request is a row in the delivery log, so "did this code go out" has
 * an answer; the code itself is cleared from the row once the delivery is final.
 * Internal only: the platform's {@code /internal/**} rule requires a service token.
 */
@RestController
@RequestMapping("/internal/notifications")
@Tag(name = "Notifications (internal)")
public class InternalOtpController {

    private static final Logger log = LoggerFactory.getLogger(InternalOtpController.class);

    public enum Purpose {
        SIGN_IN,
        VERIFY_PHONE,
        LEAD_CONTACT;

        String template() {
            return "otp." + name().toLowerCase(Locale.ROOT);
        }
    }

    public record OtpSendRequest(
            @NotNull Purpose purpose,
            @NotBlank @Size(max = 16) String channel,
            @NotBlank @Size(max = 200) String address,
            @NotBlank @Pattern(regexp = "^[0-9]{4,8}$") String code,
            @NotBlank @Size(max = 200) String dedupeKey,
            Integer expiresInMinutes) {

        /** The code never reaches a log through this record. */
        @Override
        public String toString() {
            return "OtpSendRequest[purpose=" + purpose + ", channel=" + channel + "]";
        }
    }

    private final DeliveryLog deliveries;
    private final DeliveryDispatcher dispatcher;
    private final SmsSender sms;
    private final TransactionTemplate transactions;
    private final WhatsAppSender whatsApp;

    public InternalOtpController(DeliveryLog deliveries, DeliveryDispatcher dispatcher, SmsSender sms,
            TransactionTemplate transactions, WhatsAppSender whatsApp) {
        this.whatsApp = whatsApp;
        this.deliveries = deliveries;
        this.dispatcher = dispatcher;
        this.sms = sms;
        this.transactions = transactions;
    }

    @PostMapping("/otp")
    @Operation(summary = "Send a one-time code now; 202 only once it has gone out (SMS) or been queued (EMAIL)")
    public ResponseEntity<Map<String, Object>> send(@Valid @RequestBody OtpSendRequest request) {
        String channel = request.channel().trim().toUpperCase(Locale.ROOT);
        Map<String, String> params = Map.of("code", request.code(), "expiresInMinutes",
                Integer.toString(request.expiresInMinutes() == null ? 10 : request.expiresInMinutes()));
        return switch (channel) {
            case "SMS" -> sendSms(request, params);
            case "EMAIL" -> queueEmail(request, params);
            case "WHATSAPP" -> sendWhatsApp(request, params);
            default -> problem(HttpStatus.BAD_REQUEST, "channel_unavailable",
                    "Codes cannot be sent on " + channel + " yet", null);
        };
    }

    private ResponseEntity<Map<String, Object>> sendSms(OtpSendRequest request, Map<String, String> params) {
        if (!sms.enabled()) {
            // Answered before any row is written: nothing was even attempted.
            return problem(HttpStatus.SERVICE_UNAVAILABLE, "sms_unavailable", "SMS is not available", null);
        }
        Optional<UUID> created = deliveries.enqueueClaimed(request.dedupeKey(), request.purpose().template(),
                NotificationChannel.SMS, request.address(), params);
        if (created.isEmpty()) {
            // The same request again (a retried call): it was handled the first time.
            return ResponseEntity.accepted().body(Map.of());
        }
        UUID deliveryId = created.get();
        try {
            SmsResult result = sms.send(deliveryId, request.purpose().template(), request.address(), params,
                    Kind.OTP);
            deliveries.markSent(deliveryId, true);
            deliveries.recordProviderAccepted(deliveryId, result.providerMessageId(), result.providerStatus());
            return ResponseEntity.accepted().body(Map.of());
        } catch (SmsRefused refused) {
            deliveries.markFailed(deliveryId, "SMS not sent (" + refused.reason() + ")", null, true);
            log.warn("OTP delivery {} ({}) not sent: {}", deliveryId, request.purpose(), refused.reason());
            if (refused.reason() == SmsSender.Reason.DESTINATION_LIMITED) {
                return problem(HttpStatus.TOO_MANY_REQUESTS, "destination_limited",
                        "Too many messages to this number", refused.retryAfter());
            }
            return problem(HttpStatus.SERVICE_UNAVAILABLE, "sms_unavailable", "The code could not be sent", null);
        }
    }

    /**
     * BE3-20: a code on WhatsApp because the person picked WhatsApp for it (no
     * stored opt-in needed for that). While WhatsApp is off, or has no approved
     * template for this code, the answer is 400 channel_unavailable before any
     * row is written, and the web offers SMS instead.
     */
    private ResponseEntity<Map<String, Object>> sendWhatsApp(OtpSendRequest request, Map<String, String> params) {
        String template = request.purpose().template();
        if (!whatsApp.canSend(template)) {
            return problem(HttpStatus.BAD_REQUEST, "channel_unavailable", "Codes cannot be sent on WhatsApp", null);
        }
        Optional<UUID> created = deliveries.enqueueClaimed(request.dedupeKey(), template,
                NotificationChannel.WHATSAPP, request.address(), params);
        if (created.isEmpty()) {
            return ResponseEntity.accepted().body(Map.of());
        }
        UUID deliveryId = created.get();
        try {
            String messageId = whatsApp.send(deliveryId, template, request.address(), params);
            deliveries.markSent(deliveryId, true);
            deliveries.recordProviderAccepted(deliveryId, messageId, "accepted");
            return ResponseEntity.accepted().body(Map.of());
        } catch (WhatsAppRefused refused) {
            deliveries.markFailed(deliveryId, "WhatsApp not sent (" + refused.reason() + ")", null, true);
            log.warn("OTP delivery {} ({}) not sent on WhatsApp: {}", deliveryId, request.purpose(), refused.reason());
            return switch (refused.reason()) {
                case DESTINATION_LIMITED -> problem(HttpStatus.TOO_MANY_REQUESTS, "destination_limited",
                        "Too many messages to this number", refused.retryAfter());
                case DISABLED, UNREGISTERED_TEMPLATE -> problem(HttpStatus.BAD_REQUEST, "channel_unavailable",
                        "Codes cannot be sent on WhatsApp", null);
                // The contract's "no code went out" code, whatever the channel: the web already handles it.
                default -> problem(HttpStatus.SERVICE_UNAVAILABLE, "sms_unavailable", "The code could not be sent",
                        null);
            };
        }
    }

    private ResponseEntity<Map<String, Object>> queueEmail(OtpSendRequest request, Map<String, String> params) {
        transactions.executeWithoutResult(status -> deliveries.enqueue(request.dedupeKey(),
                request.purpose().template(), NotificationChannel.EMAIL, null, request.address(), params, null)
                .ifPresent(id -> TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                dispatcher.attempt(id);
                            }
                        })));
        return ResponseEntity.accepted().body(Map.of());
    }

    private static ResponseEntity<Map<String, Object>> problem(HttpStatus status, String code, String detail,
            java.time.Duration retryAfter) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
                .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON);
        if (retryAfter != null) {
            builder.header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, retryAfter.toSeconds())));
        }
        return builder.body(Map.of("type", "about:blank", "title", status.getReasonPhrase(),
                "status", status.value(), "detail", detail, "code", code,
                "timestamp", java.time.Instant.now().toString()));
    }
}
