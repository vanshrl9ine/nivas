package com.nivas.notification.whatsapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import com.nivas.notification.delivery.DeliveryLog;

import tools.jackson.databind.json.JsonMapper;

/** BE3-20: only Meta's signature over the exact body counts; no secret means nothing is accepted. */
class WhatsAppWebhookSignatureTest {

    private static final byte[] BODY = "{\"entry\":[]}".getBytes(StandardCharsets.UTF_8);

    private final DeliveryLog deliveries = mock(DeliveryLog.class);

    private WhatsAppWebhookController controller(String secret) {
        return new WhatsAppWebhookController(new WhatsAppProperties(true, null, "1", "t", secret, "verify-me", null,
                "en", 2000, 5, 10, Duration.ofSeconds(1), Duration.ofSeconds(3), 65536), deliveries,
                JsonMapper.builder().build());
    }

    /** A webhook request as the intake filter passes it on: marked, with its bounded body. */
    static MockHttpServletRequest checked(byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", WhatsAppWebhookController.PATH);
        request.setContent(body);
        request.setAttribute(WhatsAppWebhookIntakeFilter.CHECKED, Boolean.TRUE);
        return request;
    }

    /** RC-BE-SECURITY-1: a request the intake filter did not mark is refused, its body unread. */
    @Test
    void aRequestThatDidNotPassTheIntakeFilterIsRefusedUnread() throws Exception {
        MockHttpServletRequest unchecked = new MockHttpServletRequest("POST", WhatsAppWebhookController.PATH) {
            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                throw new AssertionError("the body must not be read");
            }
        };
        assertThat(controller("app-secret").statuses(unchecked, sign("app-secret", BODY)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(deliveries);

        // Marked and signed: read and accepted.
        assertThat(controller("app-secret").statuses(checked(BODY), sign("app-secret", BODY)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void onlyTheAppSecretsSignatureOverTheExactBodyIsAccepted() throws Exception {
        WhatsAppWebhookController webhook = controller("app-secret");

        assertThat(webhook.signedByMeta(BODY, sign("app-secret", BODY))).isTrue();
        assertThat(webhook.signedByMeta(BODY, sign("app-secret", BODY).toUpperCase().replace("SHA256=", "sha256=")))
                .isTrue();
        assertThat(webhook.signedByMeta("{\"entry\":[1]}".getBytes(StandardCharsets.UTF_8),
                sign("app-secret", BODY))).isFalse();
        assertThat(webhook.signedByMeta(BODY, sign("other", BODY))).isFalse();
        assertThat(webhook.signedByMeta(BODY, "sha256=" + "0".repeat(64))).isFalse();
        assertThat(webhook.signedByMeta(BODY, "sha256=zz")).isFalse();
        assertThat(webhook.signedByMeta(BODY, null)).isFalse();

        assertThat(webhook.statuses(checked(BODY), "sha256=" + "0".repeat(64)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(deliveries);
    }

    @Test
    void withNoAppSecretNothingIsAccepted() throws Exception {
        WhatsAppWebhookController webhook = controller("");

        // Whatever is offered: an empty secret is no secret.
        assertThat(webhook.signedByMeta(BODY, sign("app-secret", BODY))).isFalse();
        assertThat(webhook.signedByMeta(BODY, "sha256=")).isFalse();
        assertThat(webhook.statuses(checked(BODY), sign("app-secret", BODY)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void theSubscriptionCheckNeedsTheVerifyToken() {
        WhatsAppWebhookController webhook = controller("app-secret");

        assertThat(webhook.verify("subscribe", "verify-me", "12345").getBody()).isEqualTo("12345");
        assertThat(webhook.verify("subscribe", "wrong", "12345").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(webhook.verify("unsubscribe", "verify-me", "12345").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }
}
