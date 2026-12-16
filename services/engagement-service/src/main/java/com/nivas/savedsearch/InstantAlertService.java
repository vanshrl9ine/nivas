package com.nivas.savedsearch;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.config.EngagementProperties;
import com.nivas.listingref.ListingRef;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.savedsearch.sponsor.AlertSponsor;
import com.nivas.searchclient.SearchDtos.SearchRequest;

/**
 * INSTANT alerts: when a listing goes live, tell the people whose saved
 * searches it matches, now rather than at the next sweep.
 *
 * <p>Runs inside the listing consumer's transaction, so the replica write, the
 * inbox row and the notification requests commit together; a redelivered
 * snapshot finds its inbox row and alerts nobody twice.
 *
 * <p>What counts as "went live" is deliberately narrow: the first snapshot the
 * replica has ever seen ACTIVE for that listing, published within
 * {@code nivas.engagement.instant-alert-max-age}. A price edit on a live listing
 * is not news, and neither is a month-old listing arriving because the replica
 * is being rebuilt from the start of the topic.
 *
 * <p>Every failure mode here degrades to "the hourly sweep will send it":
 * unreadable criteria, criteria the matcher cannot evaluate, Redis being
 * unavailable. None of them may fail the consumer, because that would hold up
 * the replica for every other listing behind this one.
 */
@Service
public class InstantAlertService {

    private static final Logger log = LoggerFactory.getLogger(InstantAlertService.class);

    private final SavedSearchRepository repository;
    private final SavedSearchService savedSearchService;
    private final AlertQuota quota;
    private final AlertNotifier notifier;
    private final EngagementProperties properties;
    private final Clock clock;
    private AlertSponsor sponsors;

    @org.springframework.beans.factory.annotation.Autowired
    void setSponsors(AlertSponsor sponsors) {
        this.sponsors = sponsors;
    }

    public InstantAlertService(SavedSearchRepository repository, SavedSearchService savedSearchService,
            AlertQuota quota, AlertNotifier notifier, EngagementProperties properties, Clock clock) {
        this.repository = repository;
        this.savedSearchService = savedSearchService;
        this.quota = quota;
        this.notifier = notifier;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return how many alerts were requested */
    @Transactional(propagation = Propagation.MANDATORY)
    public int onListingWentLive(ListingRef listing) {
        Instant publishedAt = listing.getPublishedAt();
        if (publishedAt == null || publishedAt.isBefore(clock.instant().minus(properties.instantAlertMaxAge()))) {
            return 0;
        }

        String city = listing.getCity() == null ? "" : listing.getCity().trim().toLowerCase(Locale.ROOT);
        int sent = 0;
        for (SavedSearch saved : repository.findInstantCandidates(city)) {
            if (alert(saved, listing)) {
                sent++;
            }
        }
        if (sent > 0) {
            log.info("Listing {} went live: {} instant alert(s)", listing.getId(), sent);
        }
        return sent;
    }

    private boolean alert(SavedSearch saved, ListingRef listing) {
        SearchRequest criteria;
        try {
            criteria = savedSearchService.deserialise(saved.getCriteria());
        } catch (RuntimeException ex) {
            log.warn("Saved search {} has unreadable criteria; skipping instant alert", saved.getId());
            return false;
        }
        if (!InstantAlertMatcher.supports(criteria) || !InstantAlertMatcher.matches(criteria, listing)) {
            return false;
        }

        List<UUID> claimed;
        try {
            claimed = quota.claim(saved.getId(), List.of(listing.getId()));
            if (claimed.isEmpty()) {
                return false;
            }
            if (!quota.tryConsumeDaily(saved.getUserId())) {
                // Over the cap: leave it unclaimed so the next sweep after the
                // cap resets can still include it in a digest.
                quota.unclaim(saved.getId(), claimed);
                return false;
            }
        } catch (RuntimeException ex) {
            log.debug("Alert limits unavailable; saved search {} left to the sweep", saved.getId(), ex);
            return false;
        }

        quota.releaseOnRollback(saved.getId(), saved.getUserId(), claimed);
        // Inside the consumer's transaction: the sponsor lookup is one short,
        // breaker-guarded call, and it fails open.
        AlertSponsor.Sponsor sponsor = sponsors == null ? null
                : sponsors.find(saved, criteria, List.of(listing.getId())).orElse(null);
        notifier.notifyNewMatches(saved, criteria, List.of(AlertComposer.from(listing, null)), null, sponsor,
                "saved-search:" + saved.getId() + ":listing:" + listing.getId());
        return true;
    }
}
