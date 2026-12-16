package com.nivas.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * {@code AuditableEntity} fills its timestamps through Spring Data auditing,
 * which does nothing unless switched on; without this every insert would fail
 * the NOT NULL on {@code created_at}.
 */
@Configuration(proxyBeanMethods = false)
@EnableJpaAuditing
@EnableScheduling
public class PersistenceConfig {
}
