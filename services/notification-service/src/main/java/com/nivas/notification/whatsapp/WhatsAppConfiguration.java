package com.nivas.notification.whatsapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.client.RestClient;

/** WhatsApp (BE3-20): off unless {@code NIVAS_WHATSAPP_ENABLED=true} with a number id and token (DEC-04). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WhatsAppProperties.class)
public class WhatsAppConfiguration {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppConfiguration.class);

    @Bean
    WhatsAppCloudClient whatsAppCloudClient(WhatsAppProperties properties, RestClient.Builder builder) {
        if (properties.misconfigured()) {
            log.warn("NIVAS_WHATSAPP_ENABLED=true but NIVAS_WHATSAPP_PHONE_NUMBER_ID or NIVAS_WHATSAPP_TOKEN is "
                    + "missing: WhatsApp stays off and WhatsApp codes answer 400 channel_unavailable");
        } else if (properties.active() && properties.templateMap().isEmpty()) {
            log.warn("WhatsApp is on but NIVAS_WHATSAPP_TEMPLATES names no approved template: nothing can be sent");
        }
        return new WhatsAppCloudClient(properties, builder);
    }

    /** Review B3-W3-1: the webhook's off-switch and size cap run before any other filter reads the request. */
    @Bean
    FilterRegistrationBean<WhatsAppWebhookIntakeFilter> whatsAppWebhookIntakeFilter(WhatsAppProperties properties) {
        FilterRegistrationBean<WhatsAppWebhookIntakeFilter> registration = new FilterRegistrationBean<>(
                new WhatsAppWebhookIntakeFilter(properties));
        // Every path: the filter itself matches the decoded webhook path (RC-BE-SECURITY-1).
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /** Readiness detail {@code whatsapp: enabled|disabled}; never a number id, token or secret. */
    @Bean
    HealthIndicator whatsappHealthIndicator(WhatsAppProperties properties) {
        return () -> Health.up().withDetail("whatsapp", properties.active() ? "enabled" : "disabled").build();
    }
}
