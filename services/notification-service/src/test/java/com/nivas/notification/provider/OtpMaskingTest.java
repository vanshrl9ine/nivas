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
    void aLeadAlertsBuyerDetailsNeverReachTheLogEvenWithCodesShown() {
        Map<String, String> params = Map.of("leadName", "Meera Iyer", "leadPhone", "+919812300001",
                "listingTitle", "2 BHK in Baner", "city", "Pune");
        RenderedMessage alert = new TemplateRegistry().render("lead.new", params, NotificationChannel.EMAIL);
        OutgoingMessage out = new OutgoingMessage(UUID.randomUUID(), NotificationChannel.EMAIL, "lead.new", null,
                "seller@example.test", alert, params);
        for (boolean showCodes : new boolean[] { false, true }) {
            String logged = new LoggingProvider(NotificationChannel.EMAIL, showCodes).printable(alert.body(), out);
            assertThat(logged).doesNotContain("Meera", "9812300001").contains("2 BHK in Baner")
                    .startsWith(OtpMasking.MASK + " is interested");
        }
        assertThat(OtpMasking.maskPersonal("Call +919812300001", params)).isEqualTo("Call ******");
        assertThat(OtpMasking.maskPersonal("Nothing personal", null)).isEqualTo("Nothing personal");
    }

    @Test
    void masksAddresses() {
        assertThat(OtpMasking.maskAddress("+919876543210")).isEqualTo("***210");
        assertThat(OtpMasking.maskAddress("asha@example.com")).isEqualTo("a***@example.com");
    }
}
