package com.nivas.notification.sms;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import com.nivas.notification.NotificationProperties;

/**
 * Picks the SMS gateway from {@code NIVAS_SMS_PROVIDER}: {@code logging} (the
 * default, also when unset) or {@code exotel}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SmsProperties.class)
public class SmsConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SmsConfiguration.class);

    @Bean
    @ConditionalOnProperty(prefix = "nivas.sms", name = "provider", havingValue = SmsProperties.EXOTEL)
    SmsGateway exotelSmsGateway(SmsProperties properties, RestClient.Builder builder) {
        return new ExotelSmsGateway(properties, builder);
    }

    @Bean
    @ConditionalOnProperty(prefix = "nivas.sms", name = "provider", havingValue = SmsProperties.LOGGING,
            matchIfMissing = true)
    SmsGateway loggingSmsGateway(SmsProperties properties, NotificationProperties notification) {
        if (!properties.enabled()) {
            log.warn("NIVAS_SMS_PROVIDER=logging outside local/ci/test: SMS counts as disabled and phone codes "
                    + "answer 503 sms_unavailable");
        } else if (!properties.environmentSet()) {
            // B3-W1-6: a real stack that forgot NIVAS_ENV would otherwise "send" codes to the log in silence.
            log.warn("NIVAS_ENV is not set and NIVAS_SMS_PROVIDER is logging: SMS goes to the log only. "
                    + "Set NIVAS_ENV (local, ci, test, staging, production) on every real stack");
        }
        return new LoggingSmsGateway(notification.logOtpCodes());
    }

    /** Readiness detail {@code sms: enabled|disabled}; never a host, key or number. */
    @Bean
    HealthIndicator smsHealthIndicator(SmsProperties properties) {
        return () -> Health.up().withDetail("sms", properties.enabled() ? "enabled" : "disabled").build();
    }
}
