package com.nivas.notification.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.MailSendException;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.provider.LoggingProviders.LoggingProvider;
import com.nivas.notification.provider.OutgoingMessage;
import com.nivas.notification.template.RenderedMessage;

@ExtendWith(OutputCaptureExtension.class)
class SmtpEmailProviderTest {

    /** Shaped like Angus Mail's SMTP exceptions. */
    public static class SmtpFailure extends RuntimeException {
        private final int code;

        public SmtpFailure(int code) {
            super("SMTP " + code);
            this.code = code;
        }

        public int getReturnCode() {
            return code;
        }
    }

    @Test
    void theSmtpReplyCodeIsFoundInsideTheFailure() {
        assertThat(SmtpEmailProvider.smtpReturnCode(new MailSendException("x", new SmtpFailure(550)))).isEqualTo(550);
        assertThat(SmtpEmailProvider.smtpReturnCode(new MailSendException("x",
                new IllegalStateException(new SmtpFailure(451))))).isEqualTo(451);
        assertThat(SmtpEmailProvider.smtpReturnCode(new MailSendException("connection refused"))).isZero();
    }

    /** The default (NIVAS_EMAIL_PROVIDER unset): nothing is sent, one masked line is logged. */
    @Test
    void theDefaultEmailProviderOnlyLogsAMaskedLine(CapturedOutput output) {
        new LoggingProvider(NotificationChannel.EMAIL, false).send(new OutgoingMessage(UUID.randomUUID(),
                NotificationChannel.EMAIL, "auth.password_reset_email", null, "asha@example.test",
                new RenderedMessage("Reset your Nivas password", "Open https://x.test/reset-password?token=tok-9", null,
                        false),
                Map.of("token", "tok-9")));
        assertThat(output).contains("[EMAIL]").contains("a***@example.test")
                .doesNotContain("asha@example.test").doesNotContain("tok-9");
    }
}
