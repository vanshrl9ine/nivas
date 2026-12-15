package com.nivas.lead.crm;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;

import com.nivas.lead.domain.LeadStatus;

/**
 * The seller's response-time card: how many enquiries, how many answered, and
 * how fast.
 *
 * <p>Median rather than mean on purpose: one lead answered after a two-week
 * holiday would drag a mean from "about an hour" to "about a day", which
 * misdescribes how the seller usually behaves.
 *
 * <p>Pure arithmetic over rows, so the maths is unit-tested without a database.
 *
 * @param windowDays                  the period every other figure covers
 * @param total                       enquiries received in the window
 * @param newCount                    of those, still untouched (status NEW)
 * @param responded                   of those, answered at least once
 * @param responseRatePercent         responded / total, one decimal; 0 when there are none
 * @param medianFirstResponseMinutes  over answered leads, one decimal; null when none
 */
public record LeadStats(
        long windowDays,
        long total,
        long newCount,
        long responded,
        BigDecimal responseRatePercent,
        BigDecimal medianFirstResponseMinutes) {

    public static LeadStats compute(List<LeadStatsRow> rows, Duration window) {
        long total = rows.size();
        long newCount = rows.stream().filter(r -> r.status() == LeadStatus.NEW).count();

        // Seconds, not minutes, so that rounding happens once at the end.
        long[] responseSeconds = rows.stream()
                .filter(r -> r.firstRespondedAt() != null && r.createdAt() != null)
                // A clock skew between instances could make this slightly negative;
                // "answered instantly" is the honest reading of that.
                .mapToLong(r -> Math.max(0, Duration.between(r.createdAt(), r.firstRespondedAt()).toSeconds()))
                .sorted()
                .toArray();
        long responded = responseSeconds.length;

        BigDecimal rate = total == 0
                ? BigDecimal.ZERO.setScale(1)
                : BigDecimal.valueOf(responded * 100L).divide(BigDecimal.valueOf(total), 1, RoundingMode.HALF_UP);

        return new LeadStats(window.toDays(), total, newCount, responded, rate, medianMinutes(responseSeconds));
    }

    /** @param sortedSeconds ascending */
    static BigDecimal medianMinutes(long[] sortedSeconds) {
        int n = sortedSeconds.length;
        if (n == 0) {
            return null;
        }
        BigDecimal medianSeconds = n % 2 == 1
                ? BigDecimal.valueOf(sortedSeconds[n / 2])
                : BigDecimal.valueOf(sortedSeconds[n / 2 - 1] + sortedSeconds[n / 2]).divide(BigDecimal.TWO);
        return medianSeconds.divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP);
    }
}
