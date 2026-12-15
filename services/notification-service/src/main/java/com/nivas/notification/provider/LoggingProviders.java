package com.nivas.notification.provider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.NotificationProperties;
import com.nivas.notification.template.OtpMasking;

/**
 * Stand-ins for the SMS, email and push vendors: they write the message to the
 * log and report success.
 *
 * <p>No vendor is integrated yet. Swapping one in is a new
 * {@link NotificationProvider} bean for that channel; nothing else changes,
 * because the dispatcher picks providers by channel.
 *
 * <p>OTP codes are masked unless {@code nivas.notification.log-otp-codes} is
 * set, which only local development should do: there the log is the only way
 * to read a code.
 */
@Configuration(proxyBeanMethods = false)
public class LoggingProviders {

    @Bean
    NotificationProvider smsProvider(NotificationProperties properties) {
        return new LoggingProvider(NotificationChannel.SMS, properties.logOtpCodes());
    }

    @Bean
    NotificationProvider emailProvider(NotificationProperties properties) {
        return new LoggingProvider(NotificationChannel.EMAIL, properties.logOtpCodes());
    }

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

        /** What may be written to the log for this text. */
        String printable(String text, OutgoingMessage out) {
            return logOtpCodes ? text : OtpMasking.mask(text, out.params());
        }
    }
}
