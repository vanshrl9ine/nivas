package com.nivas.notification.provider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.NotificationProperties;
import com.nivas.notification.template.OtpMasking;

/**
 * The push stand-in: it writes the message to the log and reports success.
 * Email ({@code email/}: this logging provider by default, SMTP when
 * configured) and SMS ({@code sms/}) choose their own; {@link LoggingProvider}
 * is the shared logging implementation.
 *
 * <p>OTP codes are masked unless {@code nivas.notification.log-otp-codes} is
 * set, which only local development should do: there the log is the only way
 * to read a code. A lead alert's buyer name, phone and message are always masked.
 */
@Configuration(proxyBeanMethods = false)
public class LoggingProviders {

    @Bean
    NotificationProvider pushProvider(NotificationProperties properties) {
        return new LoggingProvider(NotificationChannel.PUSH, properties.logOtpCodes());
    }

    public static class LoggingProvider implements NotificationProvider {

        private static final Logger log = LoggerFactory.getLogger(LoggingProvider.class);

        private final NotificationChannel channel;
        private final boolean logOtpCodes;

        public LoggingProvider(NotificationChannel channel, boolean logOtpCodes) {
            this.channel = channel;
            this.logOtpCodes = logOtpCodes;
        }

        @Override
        public NotificationChannel channel() {
            return channel;
        }

        @Override
        public void send(OutgoingMessage out) {
            log.info("[{}] delivery={} template={} to={} title=\"{}\" body=\"{}\"",
                    channel, out.deliveryId(), out.template(),
                    out.address() != null ? OtpMasking.maskAddress(out.address()) : out.recipientId(),
                    printable(out.message().title(), out),
                    printable(out.message().body(), out));
        }

        /** What may be written to the log for this text: never a buyer's details, codes only if asked. */
        String printable(String text, OutgoingMessage out) {
            String withoutPeople = OtpMasking.maskPersonal(text, out.params());
            return logOtpCodes ? withoutPeople : OtpMasking.mask(withoutPeople, out.params());
        }
    }
}
