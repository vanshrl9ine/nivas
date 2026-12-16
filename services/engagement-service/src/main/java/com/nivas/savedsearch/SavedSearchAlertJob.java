package com.nivas.savedsearch;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.savedsearch.domain.AlertFrequency;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.savedsearch.sponsor.AlertSponsor;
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
 * <p>DAILY and WEEKLY searches go out as digests on the digest schedule
 * ({@link #dispatchDigests}); the fixed-delay sweep handles INSTANT only.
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

    /** How many listings to name in a single alert: the email shows six. */
    private static final int MAX_MATCHES_PER_ALERT = AlertComposer.MAX_HOMES;

    private final SavedSearchRepository repository;
    private final SavedSearchService savedSearchService;
    private final SearchClient searchClient;
    private final AlertNotifier notifier;
    private final AlertQuota quota;
    private final TransactionTemplate tx;
    private final Clock clock;

    private ZoneId digestZone = ZoneId.of("Asia/Kolkata");
    private DayOfWeek weeklyDay = DayOfWeek.MONDAY;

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

    private AlertSponsor sponsors;
    private AlertLease lease;

    @Autowired
    void setSponsors(AlertSponsor sponsors) {
        this.sponsors = sponsors;
    }

    @Autowired
    void setLease(AlertLease lease) {
        this.lease = lease;
    }

    @Autowired
    void digestSchedule(@Value("${nivas.engagement.alert-digest-zone:Asia/Kolkata}") String zone,
            @Value("${nivas.engagement.alert-weekly-day:${NIVAS_ALERT_WEEKLY_DAY:MONDAY}}") String day) {
        this.digestZone = ZoneId.of(zone);
        this.weeklyDay = DayOfWeek.valueOf(day.trim().toUpperCase(java.util.Locale.ROOT));
    }

    /**
     * The INSTANT sweep: what the in-memory matcher could not evaluate, or
     * skipped, goes out within the hour.
     */
    @Scheduled(fixedDelayString = "${nivas.engagement.alert-interval:PT5M}",
            initialDelayString = "${nivas.engagement.alert-initial-delay:PT1M}")
    public void dispatchDueAlerts() {
        run(AlertFrequency.INSTANT, false);
    }

    /**
     * Digests (T-15): DAILY on every run of {@code NIVAS_ALERT_DIGEST_CRON}
     * (default 08:00 India time), WEEKLY on the run that falls on
     * {@code NIVAS_ALERT_WEEKLY_DAY} (default Monday).
     */
    @Scheduled(cron = "${nivas.engagement.alert-digest-cron:${NIVAS_ALERT_DIGEST_CRON:0 0 8 * * *}}",
            zone = "${nivas.engagement.alert-digest-zone:Asia/Kolkata}")
    public void dispatchDigests() {
        run(AlertFrequency.DAILY, true);
        if (LocalDate.now(clock.withZone(digestZone)).getDayOfWeek() == weeklyDay) {
            run(AlertFrequency.WEEKLY, true);
        }
    }

    /**
     * One pass over the searches of one frequency.
     *
     * @param scheduled true for a digest run (and the admin trigger): the
     *                  schedule decides, so the minimum interval is not checked;
     *                  the watermark still keeps anything from being sent twice
     * @return how many alerts were sent
     */
    public int run(AlertFrequency frequency, boolean scheduled) {
        Instant now = clock.instant();
        // The sweep runs every few minutes, so one page of the longest-waiting
        // searches is enough. A digest has one chance a day: it takes every id
        // up front, because alerting a search moves it in the "oldest first" order.
        List<SavedSearch> candidates = scheduled
                ? repository.findAllById(repository.findAlertCandidateIds(frequency))
                : repository.findAlertCandidates(frequency, PageRequest.of(0, MAX_SEARCHES_PER_RUN));
        int dispatched = 0;
        for (SavedSearch saved : candidates) {
            if (!scheduled && !saved.isDueAt(now)) {
                continue;
            }
            try {
                if (dispatch(saved) == Outcome.SENT) {
                    dispatched++;
                }
            } catch (RuntimeException ex) {
                // One malformed or unlucky search must not stop the rest. The
                // watermark is left untouched so it is retried next run.
                log.warn("Alert failed for saved search {}", saved.getId(), ex);
            }
        }
        if (dispatched > 0) {
            log.info("Dispatched {} {} saved-search alert(s)", dispatched, frequency);
        }
        return dispatched;
    }

    enum Outcome { SENT, NOTHING_NEW, DEFERRED, BUSY }

    /**
     * One search, under its {@link AlertLease}: another instance working on
     * the same search (or one that already alerted it since this run read the
     * row) makes this one skip it, so two digests never race for the same
     * listings and the loser never moves the watermark (review B3-W2-4).
     */
    Outcome dispatch(SavedSearch saved) {
        if (lease == null) {
            return dispatchLeased(saved);
        }
        if (!lease.take(saved.getId(), saved.getLastAlertedAt())) {
            log.debug("Saved search {} is being alerted elsewhere; skipped", saved.getId());
            return Outcome.BUSY;
        }
        try {
            return dispatchLeased(saved);
        } finally {
            lease.release(saved.getId());
        }
    }

    private Outcome dispatchLeased(SavedSearch saved) {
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
        long total = response.get().results().totalElements();
        // Before the transaction: an HTTP call, and it fails open.
        AlertSponsor.Sponsor sponsor = sponsors == null ? null
                : sponsors.find(saved, criteria, byId.keySet()).orElse(null);
        String dedupeKey = "saved-search:" + saved.getId() + ":upto:" + ranAt.toEpochMilli();
        if (advance(saved, ranAt, fresh,
                () -> notifier.notifyNewMatches(saved, criteria, alert, total, sponsor, dedupeKey))) {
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
                summary.localityName(), summary.city(), summary.bedrooms(), summary.listingType(),
                summary.coverImageUrl(), summary.priceDropPercent(), null, summary.propertyType());
    }

    private static SearchRequest withWindow(SearchRequest criteria, Instant since) {
        // Newest first regardless of the user's chosen sort: an alert is about
        // what is new, not about what is most relevant.
        return criteria.refine(since, SortOption.NEWEST, 0, MAX_MATCHES_PER_ALERT);
    }
}
