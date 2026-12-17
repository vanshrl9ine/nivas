package com.nivas.billing.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

import com.nivas.billing.BillingController;
import com.nivas.common.exception.NotFoundException;

/**
 * RC-BE-SECURITY-2: the intake filter guards every spelling of the webhook
 * path that the handler mapping accepts, and the controller handles nothing
 * the filter has not passed.
 */
class WebhookIntakePathTest {

    private static MockHttpServletRequest post(String contextPath, String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContextPath(contextPath);
        return request;
    }

    @Test
    void everyEncodingOfTheWebhookPathIsTheWebhook() {
        for (String uri : new String[] { "/api/v1/payments/webhook", "/api/v1/payments/%77ebhook",
                "/api/v1/%70ayments/webhoo%6B", "/api/v1/payments/%77%65%62%68%6f%6f%6b",
                "/api/v1/payments/webhook;x=1" }) {
            assertThat(WebhookIntakeFilter.isWebhookPath(post("", uri))).as(uri).isTrue();
        }
        assertThat(WebhookIntakeFilter.isWebhookPath(post("/m", "/m/api/v1/payments/%77ebhook"))).isTrue();
    }

    @Test
    void otherPathsAreNot() {
        for (String uri : new String[] { "/api/v1/payments/Webhook", "/api/v1/payments/%57ebhook",
                "/api/v1/payments/webhooks", "/api/v1/payments", "/api/v1/checkout" }) {
            assertThat(WebhookIntakeFilter.isWebhookPath(post("", uri))).as(uri).isFalse();
        }
    }

    @Test
    void theControllerRefusesARequestTheFilterDidNotPass() {
        BillingController controller = new BillingController(null, null, null, null, null, null,
                Clock.systemUTC());
        MockHttpServletRequest request = post("", "/api/v1/payments/webhook");
        request.setContent("{\"id\":\"evt_unfiltered\"}".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> controller.webhook(new HttpHeaders(), request))
                .isInstanceOf(NotFoundException.class);
    }
}
