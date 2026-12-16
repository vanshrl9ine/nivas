package com.nivas.notification.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.provider.LoggingProviders.LoggingProvider;
import com.nivas.notification.template.OtpMasking;
import com.nivas.notification.template.RenderedMessage;
import com.nivas.notification.template.TemplateRegistry;

class OtpMaskingTest {

    private static final Map<String, String> PARAMS = Map.of("code", "482913", "expiresInMinutes", "10");

    private final RenderedMessage otp = new TemplateRegistry().render("otp.login", PARAMS, NotificationChannel.SMS);

    private OutgoingMessage outgoing() {
        return new OutgoingMessage(UUID.randomUUID(), NotificationChannel.SMS, "otp.login", null, "+919876543210",
                otp, PARAMS);
    }

    @Test
    void masksTheCodeWhereverItAppears() {
        assertThat(OtpMasking.mask("482913 is your code (482913)", PARAMS))
                .isEqualTo("****** is your code (******)");
    }

    @Test
    void leavesTextWithoutACodeAlone() {
        assertThat(OtpMasking.mask("No code here", Map.of())).isEqualTo("No code here");
        assertThat(OtpMasking.mask("No code here", null)).isEqualTo("No code here");
    }

    @Test
    void loggingProviderMasksByDefault() {
        LoggingProvider provider = new LoggingProvider(NotificationChannel.SMS, false);
        String logged = provider.printable(otp.body(), outgoing());
        assertThat(logged).doesNotContain("482913").startsWith(OtpMasking.MASK + " is your Nivas sign-in code");
    }

    @Test
    void loggingProviderShowsCodesOnlyWhenExplicitlyEnabled() {
        LoggingProvider provider = new LoggingProvider(NotificationChannel.SMS, true);
        assertThat(provider.printable(otp.body(), outgoing())).contains("482913");
    }

    @Test
    void masksAddresses() {
        assertThat(OtpMasking.maskAddress("+919876543210")).isEqualTo("***210");
        assertThat(OtpMasking.maskAddress("asha@example.com")).isEqualTo("a***@example.com");
    }
}
