package com.nivas.analytics.promotion;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Promotion counting (BE2-16, §3.11).
 *
 * @param ipEventsPerMinute  beacon events counted per IP per minute; more are dropped
 * @param clickWindow        one counted click per token in this window (T-06)
 * @param attributionWindow  a lead counts for a placement when it arrives within
 *                           this time of the recorded click (DEC-31)
 * @param retention          how long page-view ids and recorded clicks are kept
 * @param purgeInterval      how often old rows are deleted
 */
@ConfigurationProperties(prefix = "nivas.analytics.promotion")
public record PromotionProperties(
        @DefaultValue("120") int ipEventsPerMinute,
        @DefaultValue("PT10M") Duration clickWindow,
        @DefaultValue("PT24H") Duration attributionWindow,
        @DefaultValue("PT48H") Duration retention,
        @DefaultValue("PT1H") Duration purgeInterval) {
}
