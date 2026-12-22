package com.nivas.config;

import java.time.Duration;
import java.time.Period;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Lead capture and CRM knobs.
 *
 * @param rateLimit            enquiries per caller (user id, else IP) per window
 * @param dedupeWindow         how long the same person asking about the same
 *                             listing counts as one enquiry
 * @param statsWindow          the period {@code /leads/stats} reports on
 * @param followUpBatchSize    reminders sent per transaction by the reminder job
 * @param retention            how long an enquiry or a record of a number shown is
 *                             kept (the privacy policy says 24 months)
 */
@ConfigurationProperties(prefix = "nivas.lead")
public record LeadProperties(Rule rateLimit, Duration dedupeWindow, Duration statsWindow,
        Integer followUpBatchSize, Period retention) {

    public LeadProperties {
        rateLimit = rateLimit == null ? new Rule(5, Duration.ofHours(1)) : rateLimit;
        dedupeWindow = dedupeWindow == null ? Duration.ofHours(24) : dedupeWindow;
        statsWindow = statsWindow == null ? Duration.ofDays(30) : statsWindow;
        followUpBatchSize = followUpBatchSize == null ? 200 : followUpBatchSize;
        retention = retention == null ? Period.ofMonths(24) : retention;
        // Zero or less would delete every enquiry on the next run.
        if (retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("nivas.lead.retention must be positive, not " + retention);
        }
    }

    public record Rule(int permits, Duration window) {
    }
}
