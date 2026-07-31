package com.nivas.review.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nivas.catalog.dto.PropertyDtos.LocalityResponse;
import com.nivas.search.dto.SearchDtos.PropertySummary;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class ReviewDtos {

    private ReviewDtos() {
    }

    public record UpsertReviewRequest(
            @NotNull @Min(1) @Max(5) Short rating,

            /* Optional axes — a blank one is honest, a guessed one is not. */
            @Min(1) @Max(5) Short safety,
            @Min(1) @Max(5) Short connectivity,
            @Min(1) @Max(5) Short amenities,
            @Min(1) @Max(5) Short greenery,
            @Min(1) @Max(5) Short valueForMoney,

            @Size(max = 120) String title,
            @Size(max = 4000) String body,
            @Min(0) @Max(100) Short yearsLived) {
    }

    public record ReviewResponse(
            UUID id,
            short rating,
            Short safety,
            Short connectivity,
            Short amenities,
            Short greenery,
            Short valueForMoney,
            String title,
            String body,
            Short yearsLived,
            /** First name only — a review is a public statement, an identity is not. */
            String author,
            Instant createdAt) {
    }

    /**
     * The aggregate for a locality.
     *
     * <p>Averages are null rather than zero when nobody has rated that axis.
     * Zero would render as "terrible" on a five-point scale, which is the
     * opposite of "not enough data".
     */
    public record RatingSummary(
            Double overall,
            Double safety,
            Double connectivity,
            Double amenities,
            Double greenery,
            Double valueForMoney,
            long reviewCount,
            /** Star to count, so the client can draw the distribution. */
            Map<Short, Long> histogram) {
    }

    /** Everything the dedicated locality page needs, in one request. */
    public record LocalityOverview(
            LocalityResponse locality,
            RatingSummary ratings,
            List<ReviewResponse> reviews,
            long listingCount,
            List<PropertySummary> listings) {
    }
}
