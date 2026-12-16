package com.nivas.savedsearch;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.savedsearch.sponsor.AlertSponsor;
import com.nivas.searchclient.SearchDtos.SearchRequest;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Requests delivery of an alert from notification-service, through the outbox:
 * one {@code saved_search.alert} per channel the search alerts on (EMAIL,
 * IN_APP), with the same parameters.
 *
 * <p>Going through the outbox means the requests commit with the watermark:
 * there is no window in which a search is marked alerted but no alert was ever
 * asked for, or the reverse. Wording, layout, the unsubscribe headers and
 * retries are notification-service's.
 */
@Component
public class OutboxAlertNotifier implements AlertNotifier {

    /** The §3.17.4 id; notification-service still reads the old {@code saved-search.alert}. */
    public static final String TEMPLATE = "saved_search.alert";

    private final OutboxRecorder outbox;
    private final AlertComposer composer;
    private final AlertSponsor sponsors;
    private final MeterRegistry meters;

    public OutboxAlertNotifier(OutboxRecorder outbox, AlertComposer composer, AlertSponsor sponsors,
            MeterRegistry meters) {
        this.outbox = outbox;
        this.composer = composer;
        this.sponsors = sponsors;
        this.meters = meters;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyNewMatches(SavedSearch saved, SearchRequest criteria, List<AlertMatch> matches,
            Long totalCount, AlertSponsor.Sponsor sponsor, String dedupeKey) {
        Map<String, String> params = composer.compose(saved, criteria, matches, totalCount);
        if (sponsor != null) {
            params.putAll(AlertComposer.promotion(sponsor));
            // Same transaction as the requests: an alert that rolls back showed nothing.
            sponsors.recordExposure(saved.getUserId(), sponsor);
        }
        if (saved.isInAppAlerts()) {
            request(saved, dedupeKey, "IN_APP", params);
        }
        if (saved.isEmailAlerts()) {
            request(saved, dedupeKey + ":email", "EMAIL", params);
        }
        // F-17 analytics: alerts_sent_total{frequency}.
        meters.counter("alerts_sent_total", "frequency", saved.getAlertFrequency().name().toLowerCase(java.util.Locale.ROOT))
                .increment();
    }

    private void request(SavedSearch saved, String dedupeKey, String channel, Map<String, String> params) {
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, saved.getUserId().toString(), 0,
                new NotificationRequested(dedupeKey, TEMPLATE, saved.getUserId(), null, channel, params));
    }
}
