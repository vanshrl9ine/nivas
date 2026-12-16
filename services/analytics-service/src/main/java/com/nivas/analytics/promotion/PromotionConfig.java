package com.nivas.analytics.promotion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.security.AuthorizationRules;

/** Who may call what, and the purge of page-view ids and clicks after 48 hours (PL-9). */
@Configuration
@EnableScheduling
public class PromotionConfig {

    /**
     * The beacon is public (a signed-in viewer's bearer only filters self-views);
     * the click intake is public at this service but checked for the gateway's
     * edge header. Nothing else under /api/v1/analytics opens up.
     */
    @Bean
    AuthorizationRules promotionRoutes() {
        return auth -> auth.requestMatchers(HttpMethod.POST, "/api/v1/analytics/promotion-events",
                "/api/v1/analytics/promotion-clicks").permitAll();
    }

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Component
    static class PurgeJob {

        private static final Logger log = LoggerFactory.getLogger(PurgeJob.class);

        private final PromotionService promotions;

        PurgeJob(PromotionService promotions) {
            this.promotions = promotions;
        }

        @Scheduled(fixedDelayString = "${nivas.analytics.promotion.purge-interval:PT1H}",
                initialDelayString = "${nivas.analytics.promotion.purge-interval:PT1H}")
        void purge() {
            int removed = promotions.purge();
            if (removed > 0) {
                log.info("Purged {} promotion page-view and click rows past retention", removed);
            }
        }
    }
}
