package com.nivas.notification.email;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.NotificationProperties;
import com.nivas.notification.provider.LoggingProviders.LoggingProvider;
import com.nivas.notification.provider.NotificationProvider;

/**
 * Picks the email provider from {@code NIVAS_EMAIL_PROVIDER}: {@code logging}
 * (default: a masked log line, nothing sent) or {@code smtp}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EmailProperties.class)
public class EmailConfiguration {

    private static final Logger log = LoggerFactory.getLogger(EmailConfiguration.class);

    @Bean
    @ConditionalOnProperty(prefix = "nivas.email", name = "provider", havingValue = EmailProperties.SMTP)
    NotificationProvider smtpEmailProvider(JavaMailSenderImpl sender, EmailRenderer renderer,
            EmailProperties properties) {
        log.info("Email goes out over SMTP");
        return new SmtpEmailProvider(sender, renderer, properties);
    }

    @Bean
    @ConditionalOnProperty(prefix = "nivas.email", name = "provider", havingValue = "logging", matchIfMissing = true)
    NotificationProvider loggingEmailProvider(NotificationProperties notification) {
        return new LoggingProvider(NotificationChannel.EMAIL, notification.logOtpCodes());
    }

    /** Readiness detail {@code email: enabled|disabled}; never a host or credential. */
    @Bean
    HealthIndicator emailHealthIndicator(EmailProperties properties) {
        return () -> Health.up().withDetail("email", properties.smtp() ? "enabled" : "disabled").build();
    }
}
