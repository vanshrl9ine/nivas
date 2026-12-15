package com.nivas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** Accounts, sign-in (password and phone OTP), refresh tokens, signing keys and service clients. */
@SpringBootApplication
@ConfigurationPropertiesScan
@org.springframework.data.jpa.repository.config.EnableJpaAuditing
public class IdentityServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(IdentityServiceApplication.class, args);
    }
}
