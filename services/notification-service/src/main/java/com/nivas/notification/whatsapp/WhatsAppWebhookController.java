package com.nivas.notification.whatsapp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeliveryLog;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * WhatsApp's status webhook (tech-design §A5.5).
 *
 * <p>{@code POST}: Meta signs the raw body with the app secret
 * ({@code X-Hub-Signature-256: sha256=<hex>}). A missing or wrong signature,
 * or no secret configured, is 401 and changes nothing; a good one records each
 * message status ({@code sent}, {@code delivered}, {@code read},
 * {@code failed}) on the delivery with that WhatsApp message id.
 *
 * <p>{@code GET}: the subscription check Meta makes when the webhook is
 * registered, answered only with the configured verify token.
 *
 * <p>Public (no bearer token): see {@code NotificationSecurityConfig}. The body
 * reaches this controller only through {@link WhatsAppWebhookIntakeFilter}:
 * at most 64 KB, and never while WhatsApp is off or has no app secret.
 */
@RestController
@Tag(name = "WhatsApp webhook")
public class WhatsAppWebhookController {

    public static final String PATH = "/api/v1/notifications/whatsapp/webhook";

    private static final Logger log = LoggerFactory.getLogger(WhatsAppWebhookController.class);
    private static final String SIGNATURE_PREFIX = "sha256=";

    private final WhatsAppProperties properties;
    private final DeliveryLog deliveries;
    private final ObjectMapper json;

    public WhatsAppWebhookController(WhatsAppProperties properties, DeliveryLog deliveries, ObjectMapper json) {
        this.properties = properties;
        this.deliveries = deliveries;
        this.json = json;
    }

    @PostMapping(path = PATH, consumes = MediaType.ALL_VALUE)
    @Operation(summary = "Message statuses from WhatsApp; 401 unless signed with the app secret")
    public ResponseEntity<Void> statuses(HttpServletRequest request,
            @RequestHeader(name = "X-Hub-Signature-256", required = false) String signature) throws IOException {
        // The body is read here, not bound by MVC, and only once the intake filter has
        // bounded it: a request that reached this method some other way is refused
        // unread (RC-BE-SECURITY-1, DEC-115 a).
        if (!Boolean.TRUE.equals(request.getAttribute(WhatsAppWebhookIntakeFilter.CHECKED))) {
            log.warn("WhatsApp webhook request did not pass the intake filter; refused unread");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        byte[] raw = request.getInputStream().readNBytes(properties.webhookMaxBytes() + 1);
        if (raw.length > properties.webhookMaxBytes()) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        }
        if (!signedByMeta(raw, signature)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonNode root;
        try {
            root = json.readTree(raw);
        } catch (RuntimeException ex) {
            log.warn("WhatsApp webhook body is not JSON; ignored");
            return ResponseEntity.ok().build();
        }
        int updated = 0;
        for (JsonNode entry : root.path("entry")) {
            for (JsonNode change : entry.path("changes")) {
                for (JsonNode status : change.path("value").path("statuses")) {
                    String messageId = text(status.path("id"));
                    String word = clean(text(status.path("status")));
                    if (messageId != null && word != null
                            && deliveries.recordProviderStatus(NotificationChannel.WHATSAPP, messageId, word)) {
                        updated++;
                    }
                }
            }
        }
        log.debug("WhatsApp webhook: {} delivery status(es) recorded", updated);
        return ResponseEntity.ok().build();
    }

    @GetMapping(PATH)
    @Operation(summary = "WhatsApp's subscription check: echoes hub.challenge for the configured verify token")
    public ResponseEntity<String> verify(@RequestParam(name = "hub.mode", required = false) String mode,
            @RequestParam(name = "hub.verify_token", required = false) String token,
            @RequestParam(name = "hub.challenge", required = false) String challenge) {
        String expected = properties.verifyToken();
        if (!"subscribe".equals(mode) || expected == null || expected.isBlank() || token == null || challenge == null
                || !MessageDigest.isEqual(expected.strip().getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(challenge.replaceAll("[^A-Za-z0-9_-]", ""));
    }

    /** HMAC-SHA256 of the raw body with the app secret, compared in constant time. */
    boolean signedByMeta(byte[] body, String header) {
        String secret = properties.appSecret();
        if (secret == null || secret.isBlank() || header == null || !header.startsWith(SIGNATURE_PREFIX)) {
            return false;
        }
        byte[] given;
        try {
            given = HexFormat.of().parseHex(header.substring(SIGNATURE_PREFIX.length()).strip().toLowerCase());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.strip().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(body), given);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asString();
    }

    /** The status word, reduced to letters, digits, '-' and '_'. */
    static String clean(String status) {
        if (status == null) {
            return null;
        }
        String clean = status.replaceAll("[^A-Za-z0-9_-]", "");
        return clean.isEmpty() ? null : clean.substring(0, Math.min(clean.length(), 32));
    }
}
