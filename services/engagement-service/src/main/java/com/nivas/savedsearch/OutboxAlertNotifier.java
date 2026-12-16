package com.nivas.savedsearch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.savedsearch.domain.SavedSearch;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Requests delivery of an alert from notification-service, through the outbox.
 *
 * <p>Replaces the monolith's logging notifier. Wording, channel, the
 * unsubscribe link and delivery retries are notification-service's; this
 * service names the template and passes parameters. Going through the outbox
 * means the request commits with the watermark: there is no window in which a
 * search is marked alerted but no alert was ever asked for, or the reverse.
 */
@Component
public class OutboxAlertNotifier implements AlertNotifier {

    public static final String TEMPLATE = "saved-search.alert";

    /** How many listings to name in the message parameters. */
    private static final int NAMED_LISTINGS = 5;

    private final OutboxRecorder outbox;
    private final Counter alertsRequested;

    public OutboxAlertNotifier(OutboxRecorder outbox, MeterRegistry meters) {
        this.outbox = outbox;
        this.alertsRequested = Counter.builder("nivas.saved_search.alerts")
                .description("Saved-search alerts requested from notification-service")
                .register(meters);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyNewMatches(SavedSearch saved, List<AlertMatch> matches, String dedupeKey) {
        // Parameters are strings by contract: the template renders them, it does
        // not compute with them.
        Map<String, String> params = new LinkedHashMap<>();
        params.put("savedSearchId", saved.getId().toString());
        params.put("savedSearchName", saved.getName());
        params.put("url", "/saved-searches");
        params.put("matchCount", Integer.toString(matches.size()));
        params.put("listingIds", matches.stream().map(m -> m.listingId().toString())
                .collect(Collectors.joining(",")));
        params.put("headline", Objects.toString(matches.getFirst().title(), ""));
        params.put("listings", matches.stream().limit(NAMED_LISTINGS)
                .map(OutboxAlertNotifier::describe)
                .collect(Collectors.joining("\n")));

        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, saved.getUserId().toString(), 0,
                new NotificationRequested(dedupeKey, TEMPLATE, saved.getUserId(), null, null, params));
        alertsRequested.increment();
    }

    private static String describe(AlertMatch match) {
        StringBuilder line = new StringBuilder(Objects.toString(match.title(), "A new listing"));
        String place = match.localityName() != null ? match.localityName() : match.city();
        if (place != null) {
            line.append(" — ").append(place);
        }
        if (match.price() != null) {
            line.append(" — ₹").append(match.price().toPlainString());
        }
        return line.toString();
    }
}
