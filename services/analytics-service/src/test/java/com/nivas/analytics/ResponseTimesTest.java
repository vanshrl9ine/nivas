package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.nivas.analytics.dto.AnalyticsDtos.FunnelWindow;
import com.nivas.analytics.dto.AnalyticsDtos.ResponseTimeStats;

class ResponseTimesTest {

    @Test
    void summarisesAnsweredAndUnansweredLeads() {
        ResponseTimeStats stats = ResponseTimes.summarise(30, Arrays.asList(
                Duration.ofMinutes(10),
                Duration.ofMinutes(50),
                Duration.ofHours(5),
                null,
                Duration.ofDays(3)));

        assertThat(stats.leads()).isEqualTo(5);
        assertThat(stats.responded()).isEqualTo(4);
        assertThat(stats.awaitingResponse()).isEqualTo(1);
        assertThat(stats.responseRatePercent()).isEqualTo(80.0);
        // 10, 50, 300, 4320 minutes -> median between 50 and 300
        assertThat(stats.medianMinutes()).isEqualTo(175.0);
        assertThat(stats.within1HourPercent()).isEqualTo(40.0);
        assertThat(stats.within24HoursPercent()).isEqualTo(60.0);
    }

    @Test
    void noLeadsMeansNoFigures() {
        ResponseTimeStats stats = ResponseTimes.summarise(7, List.of());
        assertThat(stats.leads()).isZero();
        assertThat(stats.responseRatePercent()).isNull();
        assertThat(stats.medianMinutes()).isNull();
        assertThat(stats.p90Minutes()).isNull();
    }

    @Test
    void funnelWindowConversion() {
        FunnelWindow window = SellerAnalyticsService.window(7, 9, 2, 1);
        assertThat(window.conversionPercent()).isEqualTo(22.22);
        assertThat(window.responseRatePercent()).isEqualTo(50.0);

        FunnelWindow empty = SellerAnalyticsService.window(30, 0, 0, 0);
        assertThat(empty.conversionPercent()).isNull();
        assertThat(empty.responseRatePercent()).isNull();
    }
}
