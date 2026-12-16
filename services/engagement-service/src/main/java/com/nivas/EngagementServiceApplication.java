package com.nivas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

/**
 * Shortlists, recently viewed, saved searches with alerts, and locality reviews.
 *
 * <p>Owns the Postgres database {@code engagement}. Keeps a narrow listing
 * replica from {@code nivas.listing.v1}, fills recently-viewed from
 * {@code nivas.listing-views.v1}, calls search-service to run saved searches and
 * listing-service to resolve localities, and asks notification-service to deliver
 * alerts through {@code nivas.notification.v1}.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableJpaAuditing
public class EngagementServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(EngagementServiceApplication.class, args);
    }
}
