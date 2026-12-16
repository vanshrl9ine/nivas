package com.nivas.notification;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

import com.nivas.notification.sms.SmsStatusController;
import com.nivas.security.AuthorizationRules;

/**
 * The service's public routes. The SMS status callback comes from the vendor,
 * which cannot hold a token; it proves itself with the signed URL instead.
 */
@Configuration(proxyBeanMethods = false)
class NotificationSecurityConfig {

    @Bean
    AuthorizationRules notificationRules() {
        return registry -> registry.requestMatchers(HttpMethod.POST, SmsStatusController.PATH,
                // BE3-17: the signed category unsubscribe token is the credential.
                com.nivas.notification.preferences.PreferencesController.UNSUBSCRIBE_PATH).permitAll();
    }
}
