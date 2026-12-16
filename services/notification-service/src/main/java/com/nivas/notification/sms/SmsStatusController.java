package com.nivas.notification.sms;

import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.SignedTokens;
import com.nivas.notification.delivery.DeliveryLog;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * The SMS provider's delivery-status callback (tech-design §A5.2).
 *
 * <p>Vendors do not sign callbacks, so the callback URL carries our own signed
 * {@code smscb} token naming the delivery. The answer is always 204, valid
 * token or not, so the endpoint tells a prober nothing; only a valid token
 * updates the delivery log. Public (no bearer token): see
 * {@code NotificationSecurityConfig}.
 */
@RestController
@Tag(name = "SMS delivery status")
public class SmsStatusController {

    public static final String PATH = "/api/v1/notifications/sms/status";

    private static final Logger log = LoggerFactory.getLogger(SmsStatusController.class);

    private final SignedTokens tokens;
    private final DeliveryLog deliveries;

    public SmsStatusController(SignedTokens tokens, DeliveryLog deliveries) {
        this.tokens = tokens;
        this.deliveries = deliveries;
    }

    @PostMapping(path = PATH, consumes = { MediaType.APPLICATION_FORM_URLENCODED_VALUE, MediaType.ALL_VALUE })
    @Operation(summary = "Delivery status from the SMS provider; 204 always")
    public ResponseEntity<Void> status(@RequestParam(name = "t", required = false) String token,
            @RequestParam MultiValueMap<String, String> form) {
        if (token != null) {
            tokens.verify(SignedTokens.SMS_CALLBACK, token)
                    .map(claims -> claims.get("d"))
                    .flatMap(SmsStatusController::uuid)
                    .ifPresent(deliveryId -> {
                        String status = status(form);
                        if (status != null && deliveries.recordProviderStatus(deliveryId, status)) {
                            log.debug("SMS delivery {} is now {}", deliveryId, status);
                        }
                    });
        }
        return ResponseEntity.noContent().build();
    }

    /** The vendor's status word, reduced to letters, digits, '-' and '_'. */
    static String status(Map<String, java.util.List<String>> form) {
        for (String field : new String[] { "Status", "status", "SmsStatus" }) {
            java.util.List<String> values = form.get(field);
            if (values != null && !values.isEmpty() && values.getFirst() != null) {
                String clean = values.getFirst().replaceAll("[^A-Za-z0-9_-]", "");
                return clean.isEmpty() ? null : clean.substring(0, Math.min(clean.length(), 32));
            }
        }
        return null;
    }

    private static java.util.Optional<UUID> uuid(Object value) {
        try {
            return java.util.Optional.of(UUID.fromString(String.valueOf(value)));
        } catch (IllegalArgumentException ex) {
            return java.util.Optional.empty();
        }
    }
}
