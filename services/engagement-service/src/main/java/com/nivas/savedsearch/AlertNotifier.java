package com.nivas.savedsearch;

import java.util.List;

import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.savedsearch.sponsor.AlertSponsor;
import com.nivas.searchclient.SearchDtos.SearchRequest;

/**
 * Where a saved-search alert goes.
 *
 * <p>A port rather than a direct call, because delivery is the part most likely
 * to change and the part that most needs stubbing in tests. The alert job and
 * the instant-alert path depend only on this. The shipped implementation,
 * {@link OutboxAlertNotifier}, asks notification-service to deliver; this
 * service never decides wording.
 */
public interface AlertNotifier {

    /**
     * Must be called inside the transaction that also advances the search's
     * watermark, so "alerted" and "alert requested" commit together.
     *
     * @param criteria   the saved criteria, for the "See all" link (null if unreadable)
     * @param totalCount how many listings match in all, when known
     * @param sponsor    the F-07 sponsored home to show after the matches, or null
     * @param dedupeKey  stable for this exact alert, so a retried request is
     *                   delivered once
     */
    void notifyNewMatches(SavedSearch savedSearch, SearchRequest criteria, List<AlertMatch> matches,
            Long totalCount, AlertSponsor.Sponsor sponsor, String dedupeKey);
}
