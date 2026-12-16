package com.nivas.delivery;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

/** The delivery report (§3.14, F-08, BE2-18). */
public final class DeliveryDtos {

    private DeliveryDtos() {
    }

    /**
     * {@code figuresAvailable} is false when analytics could not be read: the
     * placements are listed and every figure is null.
     */
    public record DeliveryReport(UUID orderId, Instant refreshedAt, boolean figuresAvailable,
            List<PlacementDelivery> placements) {
    }

    /**
     * One placement. {@code ctr} is clicks per 100 impressions to one decimal,
     * null without impressions; {@code sends} only for ALERT_EMAIL (each email
     * impression is one alert sent with the sponsor); {@code days} run from the
     * start to the last day served (today, the day before a release, or the
     * last booked day).
     */
    @JsonInclude(JsonInclude.Include.NON_ABSENT)
    public record PlacementDelivery(
            UUID placementId,
            UUID orderId,
            UUID listingId,
            String surface,
            String surfaceName,
            String scopeKey,
            String scopeName,
            LocalDate startsOn,
            LocalDate endsOn,
            String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate releasedOn,
            Long impressions,
            Long clicks,
            BigDecimal ctr,
            Long leads,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long sends,
            List<DayDelivery> days,
            List<LocalDate> ineligibleDays) {
    }

    public record DayDelivery(LocalDate day, long impressions, long clicks, long leads, boolean eligible) {
    }
}
