package com.nivas.savedsearch.dto;

import java.time.Instant;
import java.util.UUID;

import com.nivas.savedsearch.domain.AlertFrequency;
import com.nivas.searchclient.SearchDtos.SearchRequest;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class SavedSearchDtos {

    private SavedSearchDtos() {
    }

    /**
     * The channels an alert goes out on. Either may be omitted: on create it
     * defaults to true, on update it stays as it was.
     */
    public record Channels(Boolean email, Boolean inApp) {
    }

    /**
     * {@code alertFrequency}: INSTANT, DAILY, WEEKLY or OFF ("NONE" still read
     * as OFF); omitted means OFF. A city on its own is valid criteria (F-22).
     */
    public record UpsertSavedSearchRequest(
            @NotBlank @Size(max = 120) String name,
            @Valid @NotNull SearchRequest criteria,
            AlertFrequency alertFrequency,
            Channels channels) {
    }

    public record SavedSearchResponse(
            UUID id,
            String name,
            SearchRequest criteria,
            AlertFrequency alertFrequency,
            Channels channels,
            Instant lastAlertedAt,
            Instant createdAt,
            /** Listings matching this search that the user has not been alerted about yet. */
            long newMatchCount) {
    }
}
