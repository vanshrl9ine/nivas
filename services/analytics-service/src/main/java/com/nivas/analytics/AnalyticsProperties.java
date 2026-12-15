package com.nivas.analytics;

import java.time.LocalDate;
import java.time.ZoneId;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param zone the calendar a "day" in every daily table belongs to. Events carry
 *             instants; without one fixed zone a view near midnight would land on
 *             a different day depending on which pod's clock handled it.
 */
@ConfigurationProperties(prefix = "nivas.analytics")
public record AnalyticsProperties(ZoneId zone) {

    public AnalyticsProperties {
        if (zone == null) {
            zone = ZoneId.of("Asia/Kolkata");
        }
    }

    public LocalDate today() {
        return LocalDate.now(zone);
    }
}
