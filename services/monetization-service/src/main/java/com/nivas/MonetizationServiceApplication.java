package com.nivas;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** Packages, orders, payments, subscriptions, invoices, coupons and placement inventory. Publishes nivas.billing.v1. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class MonetizationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(MonetizationServiceApplication.class, args);
    }
}
