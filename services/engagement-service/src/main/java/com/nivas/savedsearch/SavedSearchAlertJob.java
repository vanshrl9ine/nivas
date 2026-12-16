package com.nivas.savedsearch;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.searchclient.SearchClient;
import com.nivas.searchclient.SearchDtos.PropertySummary;
import com.nivas.searchclient.SearchDtos.SearchRequest;
import com.nivas.searchclient.SearchDtos.SearchResponse;
import com.nivas.searchclient.SearchDtos.SortOption;

/**
 * Finds listings that have appeared since each saved search last notified its
 * owner, and hands them to {@link AlertNotifier}.
 *
 * <p>The watermark is the mechanism that makes this correct. Each search records
 * the instant it was last alerted up to, and the next run asks only for listings
 * published after it. That is what stops the job from re-sending the same
 * listings every tick — the failure mode that gets a product marked as spam.
 *
 * <p>Since the split the search is an HTTP call to search-service, which changes
 * two things from the monolith:
 * <ul>
 *   <li><b>A failed search is not "no results".</b> If search-service cannot
 *       answer, the watermark stays put and the search is retried next tick.
 *       Advancing it would silently drop every listing published in the gap.</li>
 *   <li><b>No transaction spans the call.</b> The monolith ran the whole sweep
 *       in one transaction; holding a connection across up to two hundred HTTP
 *       calls would starve the pool. Each alert commits on its own: the outbox
 *       row and the watermark together, or neither.</li>
 * </ul>
 *
 * <p>INSTANT searches are swept too, hourly. Most of their listings were already
 * announced by {@link InstantAlertService} and are filtered out by
 * {@link AlertQuota#claim}; the sweep is what covers criteria the in-memory
 * matcher cannot evaluate, and anything the instant path skipped.
 */
@Component
public class SavedSearchAlertJob {

    private static final Logger log = LoggerFactory.getLogger(SavedSearchAlertJob.class);

    /** Per run, so one tick cannot monopolise search-service. */
    private static final int MAX_SEARCHES_PER_RUN = 200;

    /** How many listings to name in a single alert. */
    private static final int MAX_MATCHES_PER_ALERT = 10;

    private final SavedSearchRepository repository;
    private final SavedSearchService savedSearchService;
    private final SearchClient searchClient;
    private final AlertNotifier notifier;
    private final AlertQuota quota;
    private final TransactionTemplate tx;
    private final Clock clock;

    public SavedSearchAlertJob(SavedSearchRepository repository, SavedSearchService savedSearchService,
            SearchClient searchClient, AlertNotifier notifier, AlertQuota quota,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.repository = repository;
        this.savedSearchService = savedSearchService;
        this.searchClient = searchClient;
        this.notifier = notifier;
        this.quota = quota;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${nivas.engagement.alert-interval:PT5M}",
            initialDelayString = "${nivas.engagement.alert-initial-delay:PT1M}")
    public void dispatchDueAlerts() {
        Instant now = clock.instant();

        List<SavedSearch> candidates = repository.findAlertCandidates(PageRequest.of(0, MAX_SEARCHES_PER_RUN));

        int dispatched = 0;
        for (SavedSearch saved : candidates) {
            if (!saved.isDueAt(now)) {
                continue;
            }
            try {
                if (dispatch(saved) == Outcome.SENT) {
                    dispatched++;
                }
            } catch (RuntimeException ex) {
                // One malformed or unlucky search must not stop the rest. The
                // watermark is left untouched so it is retried next tick.
                log.warn("Alert failed for saved search {}", saved.getId(), ex);
            }
        }

        if (dispatched > 0) {
            log.info("Dispatched {} saved-search alert(s)", dispatched);
        }
    }

    enum Outcome { SENT, NOTHING_NEW, DEFERRED }

    Outcome dispatch(SavedSearch saved) {
        SearchRequest criteria = savedSearchService.deserialise(saved.getCriteria());

        // Captured before the query runs. Advancing the watermark to a later
        // "now" would skip anything published while the search was executing.
        Instant ranAt = clock.instant();

        Optional<SearchResponse> response = searchClient.trySearch(withWindow(criteria, saved.alertWatermark()));
        if (response.isEmpty()) {
            log.debug("Search unavailable; saved search {} will be retried next run", saved.getId());
            return Outcome.DEFERRED;
        }
        List<PropertySummary> matches = response.get().results().content();

        Map<UUID, PropertySummary> byId = matches.stream()
                .collect(Collectors.toMap(m -> UUID.fromString(m.id()), Function.identity(), (a, b) -> a,
                        java.util.LinkedHashMap::new));
        List<UUID> fresh = byId.isEmpty() ? List.of() : quota.claim(saved.getId(), byId.keySet());

        if (fresh.isEmpty()) {
            // Still advance: there was genuinely nothing new (or everything was
            // already announced instantly), and not moving the watermark would
            // make the query scan an ever-widening window.
            return advance(saved, ranAt, List.of(), null) ? Outcome.NOTHING_NEW : Outcome.DEFERRED;
        }

        if (!quota.tryConsumeDaily(saved.getUserId())) {
            // Over today's cap. Hand the listings back and leave the watermark,
            // so they go out in the first run after the cap resets instead of
            // being dropped.
            quota.unclaim(saved.getId(), fresh);
            log.debug("Daily alert cap reached for user {}; deferring saved search {}",
                    saved.getUserId(), saved.getId());
            return Outcome.DEFERRED;
        }

        List<AlertMatch> alert = fresh.stream().map(byId::get).map(SavedSearchAlertJob::toMatch).toList();
        String dedupeKey = "saved-search:" + saved.getId() + ":upto:" + ranAt.toEpochMilli();
        if (advance(saved, ranAt, fresh, () -> notifier.notifyNewMatches(saved, alert, dedupeKey))) {
            return Outcome.SENT;
        }
        return Outcome.DEFERRED;
    }

    /**
     * Records the alert (if any) and moves the watermark, in one transaction.
     *
     * <p>Re-reads the row and gives up if someone else alerted it in the
     * meantime — another instance running the same sweep. The {@code version}
     * column backs this up: of two instances that both pass the check, only one
     * commits, and the loser's outbox row rolls back with it.
     */
    private boolean advance(SavedSearch seen, Instant ranAt, List<UUID> claimed, Runnable send) {
        Boolean done = tx.execute(status -> {
            SavedSearch current = repository.findById(seen.getId()).orElse(null);
            if (current == null || !Objects.equals(current.getLastAlertedAt(), seen.getLastAlertedAt())) {
                return false;
            }
            if (send != null) {
                quota.releaseOnRollback(current.getId(), current.getUserId(), claimed);
                send.run();
            }
            current.markAlerted(ranAt);
            repository.save(current);
            return true;
        });
        if (!Boolean.TRUE.equals(done) && send != null) {
            // Lost the race without rolling back: give the allowance back by hand.
            quota.unclaim(seen.getId(), claimed);
            quota.refundDaily(seen.getUserId());
        }
        return Boolean.TRUE.equals(done);
    }

    private static AlertMatch toMatch(PropertySummary summary) {
        return new AlertMatch(UUID.fromString(summary.id()), summary.title(), summary.price(),
                summary.localityName(), summary.city());
    }

    private static SearchRequest withWindow(SearchRequest criteria, Instant since) {
        // Newest first regardless of the user's chosen sort: an alert is about
        // what is new, not about what is most relevant.
        return criteria.refine(since, SortOption.NEWEST, 0, MAX_MATCHES_PER_ALERT);
    }
}
