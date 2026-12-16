package com.nivas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** Listings and localities: the system of record for the catalogue. Publishes nivas.listing.v1. */
@SpringBootApplication
@ConfigurationPropertiesScan
@org.springframework.data.jpa.repository.config.EnableJpaAuditing
public class ListingServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(ListingServiceApplication.class, args);
    }
}
