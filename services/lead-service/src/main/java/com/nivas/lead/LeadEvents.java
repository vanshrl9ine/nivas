package com.nivas.lead;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.lead.domain.Lead;
import com.nivas.listing.ListingRef;
import com.nivas.messaging.OutboxRecorder;

/**
 * Everything lead-service tells the rest of the system, recorded in the outbox
 * inside the caller's transaction (the recorder refuses to run outside one).
 *
 * <p>Keys follow {@link Topics#LEAD}: lead events are keyed by <em>listing</em>
 * id, so every enquiry about one listing lands on one partition in order, which
 * is what per-listing counters in analytics need. Because the key is not the lead,
 * the envelope's aggregateVersion is 0 ("no version for this key") rather than
 * the lead's row version, which would not be monotonic per listing. Consumers
 * that need per-lead ordering have {@code leadId} and {@code status} in the payload.
 *
 * <p>Notifications carry ids and the listing title, never the buyer's contact
 * details: the owner opens the lead in the app to see those.
 */
@Component
public class LeadEvents {

    static final String TEMPLATE_NEW = "lead.new";
    static final String TEMPLATE_FOLLOW_UP = "lead.follow-up";
    static final String TEMPLATE_CONTACT_REVEALED = "lead.contact_revealed";
    static final String CHANNEL_IN_APP = "IN_APP";

    private final OutboxRecorder outbox;

    public LeadEvents(OutboxRecorder outbox) {
        this.outbox = outbox;
    }

    public void created(Lead lead) {
        outbox.record(Topics.LEAD, EventTypes.LEAD_CREATED, lead.getListing().getId().toString(), 0,
                payload(lead));
        ListingRef listing = lead.getListing();
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, lead.getId().toString(), 0,
                new NotificationRequested(
                        "lead:" + lead.getId() + ":owner",
                        TEMPLATE_NEW,
                        listing.getOwnerId(),
                        null,
                        CHANNEL_IN_APP,
                        params(lead)));
    }

    /**
     * A first reveal of the seller's number (BE3-03): the lead, carrying the
     * promotion token it arrived with, and {@code lead.contact_revealed} to the
     * seller. The seeker's number is not in either.
     */
    public void revealed(Lead lead, String promotionToken) {
        outbox.record(Topics.LEAD, EventTypes.LEAD_CREATED, lead.getListing().getId().toString(), 0,
                payload(lead, promotionToken));
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, lead.getId().toString(), 0,
                new NotificationRequested(
                        "lead:" + lead.getId() + ":revealed",
                        TEMPLATE_CONTACT_REVEALED,
                        lead.getListing().getOwnerId(),
                        null,
                        CHANNEL_IN_APP,
                        params(lead)));
    }

    public void updated(Lead lead) {
        outbox.record(Topics.LEAD, EventTypes.LEAD_UPDATED, lead.getListing().getId().toString(), 0,
                payload(lead));
    }

    /**
     * The dedupe key includes the reminder time, so moving a follow-up re-arms it
     * (a new notification) while a retried job run for the same time does not
     * notify twice.
     */
    public void followUpDue(Lead lead) {
        Map<String, String> params = params(lead);
        params.put("followUpAt", lead.getFollowUpAt().toString());
        params.put("status", lead.getStatus().name());
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, lead.getId().toString(), 0,
                new NotificationRequested(
                        "lead:" + lead.getId() + ":follow-up:" + lead.getFollowUpAt().toEpochMilli(),
                        TEMPLATE_FOLLOW_UP,
                        lead.getListing().getOwnerId(),
                        null,
                        CHANNEL_IN_APP,
                        params));
    }

    static LeadEvent payload(Lead lead) {
        return payload(lead, null);
    }

    /**
     * {@code phoneVerified}: a reveal always comes from a verified phone; for
     * enquiries the flag arrives with F-28 (BE3-09, BE3-13).
     */
    static LeadEvent payload(Lead lead, String promotionToken) {
        ListingRef listing = lead.getListing();
        boolean reveal = lead.isContactReveal();
        return new LeadEvent(lead.getId(), listing.getId(), listing.getOwnerId(), lead.getSeekerId(),
                lead.getStatus().name(), listing.getTitle(), listing.getCity(), lead.getCreatedAt(),
                lead.getFirstRespondedAt(), lead.getVersion(),
                reveal ? LeadEvent.Source.CONTACT_REVEAL : LeadEvent.Source.ENQUIRY, reveal, promotionToken);
    }

    private static Map<String, String> params(Lead lead) {
        ListingRef listing = lead.getListing();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("leadId", lead.getId().toString());
        params.put("listingId", listing.getId().toString());
        params.put("listingTitle", listing.getTitle());
        if (listing.getCity() != null) {
            params.put("city", listing.getCity());
        }
        // Where the notification opens: a site path, never an absolute URL, so
        // a notification can only ever send the seller somewhere on Nivas.
        params.put("url", "/dashboard/leads");
        return params;
    }
}
