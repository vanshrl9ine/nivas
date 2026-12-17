package com.nivas.notification.whatsapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.nivas.notification.caps.SendCaps;
import com.nivas.notification.whatsapp.WhatsAppCloudClient.WhatsAppApiException;
import com.nivas.notification.whatsapp.WhatsAppSender.Reason;
import com.nivas.notification.whatsapp.WhatsAppSender.WhatsAppRefused;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** BE3-20: off by default, approved templates only, the caps, and never a buyer's details. */
class WhatsAppSenderTest {

    private static final String TO = "+919876543210";

    private final WhatsAppCloudClient client = mock(WhatsAppCloudClient.class);
    private final WhatsAppCaps caps = mock(WhatsAppCaps.class);

    private static WhatsAppProperties properties(Boolean enabled, String token, String templates) {
        return new WhatsAppProperties(enabled, null, "1234567890", token, "app-secret", null, templates, "en",
                2000, 5, 10, Duration.ofSeconds(1), Duration.ofSeconds(3), 65536);
    }

    private WhatsAppSender sender(WhatsAppProperties properties) {
        return new WhatsAppSender(properties, client, caps, new SimpleMeterRegistry());
    }

    private final WhatsAppSender on = sender(properties(true, "wa-token",
            "otp.sign_in=nivas_sign_in_code,lead.new=nivas_new_enquiry:en_GB"));

    @Test
    void offByDefaultAndWithoutANumberIdOrToken() {
        assertThat(properties(null, "t", "lead.new=x").active()).isFalse();
        assertThat(properties(false, "t", "lead.new=x").active()).isFalse();
        assertThat(properties(true, " ", "lead.new=x").active()).isFalse();
        assertThat(properties(true, " ", "lead.new=x").misconfigured()).isTrue();
        assertThat(properties(true, "t", null).active()).isTrue();
        assertThat(properties(true, "secret-token", null).toString()).doesNotContain("secret-token");

        WhatsAppSender off = sender(properties(null, "t", "lead.new=x"));
        assertThat(off.canSend("lead.new")).isFalse();
        assertThatThrownBy(() -> off.send(UUID.randomUUID(), "lead.new", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class, ex -> assertThat(ex.reason()).isEqualTo(Reason.DISABLED));
        verifyNoInteractions(client, caps);
    }

    @Test
    void templatesAreReadAsOurIdEqualsApprovedNameWithAnOptionalLanguage() {
        assertThat(properties(true, "t", " otp.sign_in = nivas_code , lead.new=nivas_lead:hi,broken, =x").templateMap())
                .containsExactly(
                        Map.entry("otp.sign_in", new WhatsAppProperties.ApprovedTemplate("nivas_code", "en")),
                        Map.entry("lead.new", new WhatsAppProperties.ApprovedTemplate("nivas_lead", "hi")));
        assertThat(on.canSend("lead.new")).isTrue();
        assertThat(on.canSend("otp.login")).isTrue();
        assertThat(on.canSend("otp.verify_phone")).isFalse();
    }

    @Test
    void aLeadAlertSendsTheTitleAndCityOnlyNeverTheBuyer() {
        when(caps.take(anyString(), anyString())).thenReturn(SendCaps.Decision.ALLOWED);
        when(client.sendTemplate(anyString(), anyString(), anyString(), anyList(), any())).thenReturn("wamid.1");

        String id = on.send(UUID.randomUUID(), "lead.new", "98765 43210", Map.of("listingTitle", "2 BHK\nin Baner",
                "city", "Pune", "leadName", "Meera", "leadPhone", "+919812300001", "message", "Call me"));

        assertThat(id).isEqualTo("wamid.1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> values = ArgumentCaptor.forClass(List.class);
        verify(client).sendTemplate(eq(TO), eq("nivas_new_enquiry"), eq("en_GB"), values.capture(), eq(null));
        assertThat(values.getValue()).containsExactly("2 BHK in Baner", "Pune");
        verify(caps).take(TO, "lead.new");
    }

    @Test
    void aCodeGoesInTheBodyAndTheCopyButtonAndCountsAsSignIn() {
        when(caps.take(anyString(), anyString())).thenReturn(SendCaps.Decision.ALLOWED);

        on.send(UUID.randomUUID(), "otp.login", TO, Map.of("code", "482913", "expiresInMinutes", "10"));

        verify(client).sendTemplate(TO, "nivas_sign_in_code", "en", List.of("482913"), "482913");
        verify(caps).take(TO, SendCaps.SIGN_IN_TEMPLATE);
    }

    @Test
    void refusalsBeforeTheApiCostNothing() {
        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "billing.receipt", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class,
                        ex -> assertThat(ex.reason()).isEqualTo(Reason.UNREGISTERED_TEMPLATE));
        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "lead.new", "+14155550100", Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class,
                        ex -> assertThat(ex.reason()).isEqualTo(Reason.INVALID_NUMBER));
        verifyNoInteractions(client, caps);

        when(caps.take(anyString(), anyString()))
                .thenReturn(new SendCaps.Decision(SendCaps.Outcome.DESTINATION_LIMITED, Duration.ofMinutes(20)));
        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "lead.new", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(Reason.DESTINATION_LIMITED);
                    assertThat(ex.retryAfter()).isEqualTo(Duration.ofMinutes(20));
                });
        verifyNoInteractions(client);
        verify(caps, never()).release(anyString(), anyString());
    }

    /** Review B3-W3-4: the slot comes back only when the answer proves nothing went out. */
    @Test
    void theCapSlotComesBackOnlyWhenNothingCanHaveBeenSent() {
        when(caps.take(anyString(), anyString())).thenReturn(SendCaps.Decision.ALLOWED);
        when(client.sendTemplate(anyString(), anyString(), anyString(), anyList(), any()))
                .thenThrow(new WhatsAppApiException("Could not connect to WhatsApp", true, true))
                .thenThrow(new WhatsAppApiException("WhatsApp answered HTTP 400", false, true))
                .thenThrow(new WhatsAppApiException("WhatsApp answered HTTP 503", true, false))
                .thenThrow(new WhatsAppApiException("WhatsApp did not answer in time", false, false));

        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "lead.new", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class,
                        ex -> assertThat(ex.reason()).isEqualTo(Reason.PROVIDER_FAILED));
        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "lead.new", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class,
                        ex -> assertThat(ex.reason()).isEqualTo(Reason.PROVIDER_REJECTED));
        verify(caps, org.mockito.Mockito.times(2)).release(TO, "lead.new");

        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "lead.new", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class,
                        ex -> assertThat(ex.reason()).isEqualTo(Reason.PROVIDER_FAILED));
        assertThatThrownBy(() -> on.send(UUID.randomUUID(), "lead.new", TO, Map.of()))
                .isInstanceOfSatisfying(WhatsAppRefused.class,
                        ex -> assertThat(ex.reason()).isEqualTo(Reason.OUTCOME_UNKNOWN));
        verify(caps, org.mockito.Mockito.times(2)).release(anyString(), anyString());
    }

    @Test
    void onlyAFailureBeforeTheRequestWentOutCountsAsNeverSent() {
        assertThat(WhatsAppCloudClient.neverReachedWhatsApp(new org.springframework.web.client.ResourceAccessException(
                "I/O error", new java.net.ConnectException("Connection refused")))).isTrue();
        assertThat(WhatsAppCloudClient.neverReachedWhatsApp(new org.springframework.web.client.ResourceAccessException(
                "I/O error", new java.net.SocketTimeoutException("Connect timed out")))).isTrue();
        assertThat(WhatsAppCloudClient.neverReachedWhatsApp(new org.springframework.web.client.ResourceAccessException(
                "I/O error", new java.net.SocketTimeoutException("Read timed out")))).isFalse();
    }

    @Test
    void valuesAreMadeAcceptableToWhatsApp() {
        assertThat(WhatsAppTemplates.clean("a\r\n\tb     c")).isEqualTo("a b   c");
        assertThat(WhatsAppTemplates.clean(null)).isEqualTo("-");
        assertThat(WhatsAppTemplates.clean("x".repeat(300))).hasSize(200);
    }
}
