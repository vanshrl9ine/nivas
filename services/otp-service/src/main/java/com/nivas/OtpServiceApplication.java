package com.nivas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** One-time codes: issue, verify and rate-limit. Redis only; delivery is notification-service's job. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class OtpServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(OtpServiceApplication.class, args);
    }
}
