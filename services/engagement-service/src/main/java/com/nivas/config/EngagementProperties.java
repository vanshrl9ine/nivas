package com.nivas.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Alerting knobs.
 *
 * @param alertInterval           how often the scheduled saved-search sweep runs
 * @param maxAlertsPerUserPerDay  across all of a user's saved searches, instant
 *                                and scheduled together — the number past which
 *                                alerts stop being useful and start being spam
 * @param instantAlertMaxAge      a listing that went live longer ago than this is
 *                                not "instant" any more (consumer lag, a replay);
 *                                the scheduled sweep picks it up instead
 */
@ConfigurationProperties(prefix = "nivas.engagement")
public record EngagementProperties(
        @DefaultValue("PT5M") Duration alertInterval,
        @DefaultValue("10") int maxAlertsPerUserPerDay,
        @DefaultValue("PT1H") Duration instantAlertMaxAge) {
}
