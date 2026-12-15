package com.nivas.analytics;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import com.nivas.analytics.dto.AnalyticsDtos.ResponseTimeStats;
import com.nivas.analytics.market.MarketMath;

/** Response-time arithmetic, separate from the query so it can be unit tested. */
final class ResponseTimes {

    private ResponseTimes() {
    }

    /**
     * @param responseTimes one entry per lead in the window: the time to first
     *                      response, or null if the lead is still unanswered
     */
    static ResponseTimeStats summarise(int days, List<Duration> responseTimes) {
        long leads = responseTimes.size();
        List<Duration> answered = responseTimes.stream().filter(Objects::nonNull).toList();
        long responded = answered.size();

        // Negative durations would mean a clock skew between lead-service's
        // timestamps; clamp rather than let one bad row drag the median below 0.
        double[] minutes = MarketMath.sorted(answered.stream()
                .map(d -> Math.max(0, d.toSeconds()) / 60.0)
                .toList());

        long withinHour = answered.stream().filter(d -> d.compareTo(Duration.ofHours(1)) <= 0).count();
        long withinDay = answered.stream().filter(d -> d.compareTo(Duration.ofHours(24)) <= 0).count();

        return new ResponseTimeStats(
                days,
                leads,
                responded,
                leads - responded,
                percent(responded, leads),
                MarketMath.oneDecimal(MarketMath.median(minutes)),
                MarketMath.oneDecimal(MarketMath.percentile(minutes, 90)),
                // Of all leads, not of answered ones: a seller who answers one lead
                // in five minutes and ignores nine has not answered 100% within an hour.
                percent(withinHour, leads),
                percent(withinDay, leads));
    }

    /** Null rather than zero when there is nothing to divide by. */
    static Double percent(long part, long whole) {
        if (whole <= 0) {
            return null;
        }
        return MarketMath.oneDecimal(part * 100.0 / whole);
    }
}
