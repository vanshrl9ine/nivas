package com.nivas.analytics.promotion;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Shapes of §3.11. */
public final class PromotionDtos {

    private PromotionDtos() {
    }

    public record EventsRequest(String pageViewId, List<EventItem> events) {
    }

    public record EventItem(String token, String type) {
    }

    public record ClickRequest(String token, String userAgent, String secFetchUser, String method) {
    }

    /** {@code LIVE} with where to send the visitor, or {@code GONE} with the city to send them to instead. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClickResponse(String state, String ref, String slug, String citySlug) {

        static ClickResponse live(String ref, String slug, String citySlug) {
            return new ClickResponse("LIVE", ref, slug, citySlug);
        }

        static ClickResponse gone(String citySlug) {
            return new ClickResponse("GONE", null, null, citySlug);
        }
    }

    public record PlacementStats(UUID placementId, List<DayStats> days) {
    }

    public record DayStats(LocalDate day, long impressions, long clicks, long leads, boolean eligible) {
    }
}
