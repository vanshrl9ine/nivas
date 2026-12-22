package com.nivas.savedsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import com.nivas.common.PageResponse;
import com.nivas.savedsearch.domain.AlertFrequency;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.searchclient.SearchClient;
import com.nivas.searchclient.SearchDtos.PropertySummary;
import com.nivas.searchclient.SearchDtos.SearchResponse;
import com.nivas.users.DeletedUsers;

import tools.jackson.databind.json.JsonMapper;

/**
 * The sweep's failure handling: a search that could not run must never be
 * recorded as "alerted", and the daily cap must defer rather than drop.
 */
class SavedSearchAlertJobTest {

    private static final Instant NOW = Instant.parse("2026-12-15T09:00:00Z");

    private final SavedSearchRepository repository = mock(SavedSearchRepository.class);
    private final SearchClient search = mock(SearchClient.class);
    private final AlertNotifier notifier = mock(AlertNotifier.class);
    private final AlertQuota quota = mock(AlertQuota.class);
    private SavedSearchAlertJob job;
    private SavedSearch saved;

    @BeforeEach
    void setUp() {
        SavedSearchService service = new SavedSearchService(repository, search, JsonMapper.builder().build(),
                mock(DeletedUsers.class), mock(PlatformTransactionManager.class));
        job = new SavedSearchAlertJob(repository, service, search, notifier, quota,
                mock(PlatformTransactionManager.class), Clock.fixed(NOW, ZoneOffset.UTC));

        saved = new SavedSearch(UUID.randomUUID(), "2 BHK Koramangala", "{\"city\":\"Bengaluru\"}",
                AlertFrequency.DAILY);
        ReflectionTestUtils.setField(saved, "id", UUID.randomUUID());
        ReflectionTestUtils.setField(saved, "createdAt", NOW.minusSeconds(86_400 * 3), Instant.class);
        when(repository.findById(saved.getId())).thenReturn(Optional.of(saved));
    }

    @Test
    @DisplayName("search-service failing leaves the watermark where it was")
    void searchFailureDefers() {
        when(search.trySearch(any())).thenReturn(Optional.empty());

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.DEFERRED);

        assertThat(saved.getLastAlertedAt()).isNull();
        verify(repository, never()).save(any());
        verifyNoInteractions(notifier, quota);
    }

    @Test
    @DisplayName("an empty result still advances the watermark")
    void nothingNewAdvances() {
        when(search.trySearch(any())).thenReturn(Optional.of(response()));

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.NOTHING_NEW);

        assertThat(saved.getLastAlertedAt()).isEqualTo(NOW);
        verifyNoInteractions(notifier);
    }

    @Test
    @DisplayName("new matches are sent, then the watermark moves to when the search ran")
    void matchesAreSent() {
        UUID listing = UUID.randomUUID();
        when(search.trySearch(any())).thenReturn(Optional.of(response(listing)));
        when(quota.claim(any(), any())).thenReturn(List.of(listing));
        when(quota.tryConsumeDaily(saved.getUserId())).thenReturn(true);

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.SENT);

        verify(notifier).notifyNewMatches(any(), any(), any(), any(), any(), anyString());
        assertThat(saved.getLastAlertedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("a digest run sends whatever is new without waiting out the interval; the sweep waits")
    void digestRunsIgnoreTheIntervalTheSweepDoesNot() {
        saved.markAlerted(NOW.minusSeconds(3_600));
        UUID listing = UUID.randomUUID();
        when(repository.findAlertCandidates(org.mockito.ArgumentMatchers.eq(AlertFrequency.DAILY), any()))
                .thenReturn(List.of(saved));
        when(repository.findAlertCandidateIds(AlertFrequency.DAILY)).thenReturn(List.of(saved.getId()));
        when(repository.findAllById(List.of(saved.getId()))).thenReturn(List.of(saved));
        when(search.trySearch(any())).thenReturn(Optional.of(response(listing)));
        when(quota.claim(any(), any())).thenReturn(List.of(listing));
        when(quota.tryConsumeDaily(saved.getUserId())).thenReturn(true);

        assertThat(job.run(AlertFrequency.DAILY, false)).as("an hour after the last: not due").isZero();
        verifyNoInteractions(notifier);

        assertThat(job.run(AlertFrequency.DAILY, true)).isEqualTo(1);
        verify(notifier).notifyNewMatches(org.mockito.ArgumentMatchers.eq(saved), any(), any(),
                org.mockito.ArgumentMatchers.eq(1L), any(), anyString());
    }

    @Test
    @DisplayName("the fixed-delay sweep only looks at INSTANT searches")
    void theSweepIsInstantOnly() {
        job.dispatchDueAlerts();

        verify(repository).findAlertCandidates(org.mockito.ArgumentMatchers.eq(AlertFrequency.INSTANT), any());
        verify(repository, never()).findAlertCandidates(org.mockito.ArgumentMatchers.eq(AlertFrequency.DAILY), any());
    }

    @Test
    @DisplayName("listings already announced instantly are not sent again")
    void alreadyAnnouncedSkipped() {
        UUID listing = UUID.randomUUID();
        when(search.trySearch(any())).thenReturn(Optional.of(response(listing)));
        when(quota.claim(any(), any())).thenReturn(List.of());

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.NOTHING_NEW);
        verifyNoInteractions(notifier);
    }

    @Test
    @DisplayName("over the daily cap: nothing sent, claims handed back, watermark untouched")
    void dailyCapDefers() {
        UUID listing = UUID.randomUUID();
        when(search.trySearch(any())).thenReturn(Optional.of(response(listing)));
        when(quota.claim(any(), any())).thenReturn(List.of(listing));
        when(quota.tryConsumeDaily(saved.getUserId())).thenReturn(false);

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.DEFERRED);

        verify(quota).unclaim(saved.getId(), List.of(listing));
        verifyNoInteractions(notifier);
        assertThat(saved.getLastAlertedAt()).isNull();
    }

    @Test
    @DisplayName("review B3-W2-4: a search another instance is alerting is skipped, untouched")
    void aSearchLeasedElsewhereIsSkipped() {
        AlertLease lease = mock(AlertLease.class);
        job.setLease(lease);
        when(lease.take(saved.getId(), null)).thenReturn(false);

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.BUSY);

        verifyNoInteractions(search, quota, notifier);
        verify(repository, never()).save(any());
        verify(lease, never()).release(any());
        assertThat(saved.getLastAlertedAt()).isNull();
    }

    @Test
    @DisplayName("review B3-W2-4: the lease is released after the search, also when it fails")
    void theLeaseIsReleasedAfterwards() {
        AlertLease lease = mock(AlertLease.class);
        job.setLease(lease);
        when(lease.take(saved.getId(), null)).thenReturn(true);
        UUID listing = UUID.randomUUID();
        when(search.trySearch(any())).thenReturn(Optional.of(response(listing)));
        when(quota.claim(any(), any())).thenReturn(List.of(listing));
        when(quota.tryConsumeDaily(saved.getUserId())).thenReturn(true);

        assertThat(job.dispatch(saved)).isEqualTo(SavedSearchAlertJob.Outcome.SENT);
        verify(lease).release(saved.getId());

        when(lease.take(saved.getId(), NOW)).thenReturn(true);
        when(search.trySearch(any())).thenThrow(new IllegalStateException("boom"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> job.dispatch(saved))
                .isInstanceOf(IllegalStateException.class);
        verify(lease, org.mockito.Mockito.times(2)).release(saved.getId());
    }

    private static SearchResponse response(UUID... ids) {
        List<PropertySummary> content = java.util.Arrays.stream(ids)
                .map(id -> new PropertySummary(id.toString(), "A flat", "RENT", "APARTMENT", BigDecimal.TEN, null,
                        (short) 2, null, null, null, "Koramangala", "Bengaluru", null, null, false, null, null, 1,
                        null, 0L, NOW, null, null))
                .toList();
        return new SearchResponse(PageResponse.of(content, 0, 10, content.size()), Map.of(), null, 1);
    }
}
