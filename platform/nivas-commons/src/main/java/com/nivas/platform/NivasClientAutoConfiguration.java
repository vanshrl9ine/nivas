package com.nivas.platform;

import java.time.Clock;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceClientProperties;
import com.nivas.client.ClientCredentialsTokenProvider;
import com.nivas.client.ServiceClients;
import com.nivas.client.ServiceTokenProvider;

/**
 * Outbound service-to-service calls. Active only in services that call others,
 * which is detected by their having client credentials configured.
 */
@AutoConfiguration(afterName = "org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration")
@EnableConfigurationProperties(ServiceClientProperties.class)
public class NivasClientAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "nivas.client", name = "id")
    ServiceTokenProvider serviceTokenProvider(RestClient.Builder builder, ServiceClientProperties properties,
            Clock clock) {
        return new ClientCredentialsTokenProvider(builder, properties.client(), properties.http(), clock);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "nivas.client", name = "id")
    ServiceClients serviceClients(RestClient.Builder builder, ServiceClientProperties properties,
            ServiceTokenProvider tokens) {
        return new ServiceClients(builder, properties, tokens);
    }
}
