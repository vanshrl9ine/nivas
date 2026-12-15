package com.nivas.lead.crm;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.nivas.lead.domain.LeadStatus;

class LeadStatsTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");
    private static final Duration WINDOW = Duration.ofDays(30);

    @Test
    void emptyInboxHasZeroRateAndNoMedian() {
        LeadStats stats = LeadStats.compute(List.of(), WINDOW);
        assertThat(stats.total()).isZero();
        assertThat(stats.responseRatePercent()).isEqualByComparingTo("0");
        assertThat(stats.medianFirstResponseMinutes()).isNull();
        assertThat(stats.windowDays()).isEqualTo(30);
    }

    @Test
    void countsRateAndOddMedian() {
        LeadStats stats = LeadStats.compute(List.of(
                row(LeadStatus.NEW, null),
                row(LeadStatus.CONTACTED, Duration.ofMinutes(10)),
                row(LeadStatus.QUALIFIED, Duration.ofMinutes(30)),
                // The outlier that a mean would be dragged by.
                row(LeadStatus.CLOSED, Duration.ofDays(14))), WINDOW);

        assertThat(stats.total()).isEqualTo(4);
        assertThat(stats.newCount()).isEqualTo(1);
        assertThat(stats.responded()).isEqualTo(3);
        assertThat(stats.responseRatePercent()).isEqualByComparingTo("75.0");
        assertThat(stats.medianFirstResponseMinutes()).isEqualByComparingTo("30.0");
    }

    @Test
    void evenMedianAveragesTheMiddleTwo() {
        LeadStats stats = LeadStats.compute(List.of(
                row(LeadStatus.CONTACTED, Duration.ofMinutes(5)),
                row(LeadStatus.CONTACTED, Duration.ofSeconds(10 * 60 + 30)),
                row(LeadStatus.CONTACTED, Duration.ofMinutes(20)),
                row(LeadStatus.CONTACTED, Duration.ofHours(2))), WINDOW);

        // (630s + 1200s) / 2 = 915s = 15.25 min -> 15.3
        assertThat(stats.medianFirstResponseMinutes()).isEqualByComparingTo("15.3");
        assertThat(stats.responseRatePercent()).isEqualByComparingTo("100.0");
    }

    @Test
    void rateRoundsToOneDecimal() {
        LeadStats stats = LeadStats.compute(List.of(
                row(LeadStatus.CONTACTED, Duration.ofMinutes(1)),
                row(LeadStatus.NEW, null),
                row(LeadStatus.NEW, null)), WINDOW);
        assertThat(stats.responseRatePercent()).isEqualByComparingTo(new BigDecimal("33.3"));
    }

    @Test
    void negativeSkewCountsAsInstant() {
        LeadStats stats = LeadStats.compute(List.of(
                new LeadStatsRow(LeadStatus.CONTACTED, T0, T0.minusSeconds(3))), WINDOW);
        assertThat(stats.medianFirstResponseMinutes()).isEqualByComparingTo("0");
    }

    private static LeadStatsRow row(LeadStatus status, Duration responseAfter) {
        return new LeadStatsRow(status, T0, responseAfter == null ? null : T0.plus(responseAfter));
    }
}
