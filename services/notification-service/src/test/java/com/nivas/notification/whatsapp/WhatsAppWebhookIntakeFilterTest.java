package com.nivas.notification.whatsapp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;

/** Review B3-W3-1: nothing reads a webhook body when WhatsApp is off, and never more than the cap. */
class WhatsAppWebhookIntakeFilterTest {

    private static final int MAX = 1024;

    private static WhatsAppProperties properties(Boolean enabled, String appSecret) {
        return new WhatsAppProperties(enabled, null, "1", "t", appSecret, null, null, "en", 2000, 5, 10,
                Duration.ofSeconds(1), Duration.ofSeconds(3), MAX);
    }

    /** A webhook request whose body counts how much of it was read; {@code declared} -1 is chunked. */
    private static final class Webhook extends MockHttpServletRequest {

        private final long declared;
        private final long size;
        final AtomicBoolean touched = new AtomicBoolean();
        long read;

        Webhook(long declared, long size) {
            super("POST", WhatsAppWebhookController.PATH);
            this.declared = declared;
            this.size = size;
        }

        @Override
        public long getContentLengthLong() {
            return declared;
        }

        @Override
        public int getContentLength() {
            return (int) declared;
        }

        @Override
        public ServletInputStream getInputStream() {
            touched.set(true);
            return new ServletInputStream() {
                @Override
                public int read() {
                    if (read >= size) {
                        return -1;
                    }
                    read++;
                    return '{';
                }

                @Override
                public boolean isFinished() {
                    return read >= size;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                }
            };
        }
    }

    private static MockHttpServletResponse run(WhatsAppProperties properties, Webhook request,
            AtomicReference<ServletRequest> passed) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new WhatsAppWebhookIntakeFilter(properties).doFilter(request, response,
                (req, res) -> passed.set(req));
        return response;
    }

    @Test
    void whileWhatsAppIsOffOrHasNoSecretTheBodyIsNeverRead() throws Exception {
        for (WhatsAppProperties off : new WhatsAppProperties[] { properties(null, "secret"),
                properties(true, " ") }) {
            Webhook request = new Webhook(-1, 50_000_000);
            AtomicReference<ServletRequest> passed = new AtomicReference<>();
            assertThat(run(off, request, passed).getStatus()).isEqualTo(401);
            assertThat(request.touched).isFalse();
            assertThat(passed.get()).isNull();
        }
    }

    @Test
    void aBodyOverTheCapIs413DeclaredOrNotAndIsNeverReadWhole() throws Exception {
        Webhook declared = new Webhook(50_000_000, 50_000_000);
        AtomicReference<ServletRequest> passed = new AtomicReference<>();
        assertThat(run(properties(true, "secret"), declared, passed).getStatus()).isEqualTo(413);
        assertThat(declared.touched).isFalse();

        Webhook chunked = new Webhook(-1, 50_000_000);
        MockHttpServletResponse response = run(properties(true, "secret"), chunked, passed);
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("payload_too_large");
        assertThat(chunked.read).isEqualTo(MAX + 1);
        assertThat(passed.get()).isNull();
    }

    @Test
    void aBodyWithinTheCapReachesTheControllerWhole() throws Exception {
        Webhook request = new Webhook(-1, MAX);
        AtomicReference<ServletRequest> passed = new AtomicReference<>();
        assertThat(run(properties(true, "secret"), request, passed).getStatus()).isEqualTo(200);
        assertThat(passed.get().getInputStream().readAllBytes()).hasSize(MAX);
    }

    @Test
    void otherRoutesAndTheSubscriptionCheckAreLeftAlone() throws IOException, Exception {
        MockHttpServletRequest get = new MockHttpServletRequest("GET", WhatsAppWebhookController.PATH);
        AtomicReference<ServletRequest> passed = new AtomicReference<>();
        new WhatsAppWebhookIntakeFilter(properties(null, null)).doFilter(get, new MockHttpServletResponse(),
                (req, res) -> passed.set(req));
        assertThat(passed.get()).isSameAs(get);
    }
}
