package com.nivas.shortlist.dto;

import java.time.Instant;
import java.util.List;

import com.nivas.listingref.ListingCard;

import jakarta.validation.constraints.Size;

public final class ShortlistDtos {

    private ShortlistDtos() {
    }

    public record SaveRequest(@Size(max = 280) String note) {
    }

    /** {@code listing.available} is false for a listing that has since gone off the market. */
    public record SavedListing(ListingCard listing, String note, Instant savedAt) {
    }

    /**
     * One attribute across every listing being compared.
     *
     * <p>{@code differs} is computed server-side because it is a property of the
     * set rather than of any listing, and every client would otherwise re-derive
     * the same thing — differently.
     */
    public record ComparisonRow(String label, List<String> values, boolean differs) {
    }

    public record ComparisonResponse(
            List<ListingCard> listings,
            List<ComparisonRow> rows,
            /** How many attributes actually separate these listings. */
            long differingCount) {
    }
}
