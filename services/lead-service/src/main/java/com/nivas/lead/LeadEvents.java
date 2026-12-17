package com.nivas.lead;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * <p>A seller's lead alerts ({@code lead.new}, {@code lead.contact_revealed})
 * go out on IN_APP, EMAIL and SMS, one command per channel, and are the only
 * notifications that carry the buyer's name and phone: they go to the seller
 * the buyer contacted, who sees the same in the CRM. No event on
 * {@code nivas.lead.v1} and no other notification carries contact details.
 */
@Component
public class LeadEvents {

    static final String TEMPLATE_NEW = "lead.new";
    static final String TEMPLATE_FOLLOW_UP = "lead.follow-up";
    static final String TEMPLATE_ENQUIRY_SENT = "lead.enquiry_sent";
    /** The seeker's receipt (BE3-17): in the app and by email; never SMS. */
    static final List<String> SEEKER_RECEIPT_CHANNELS = List.of("IN_APP", "EMAIL");
    static final String TEMPLATE_CONTACT_REVEALED = "lead.contact_revealed";
    static final String CHANNEL_IN_APP = "IN_APP";
    /**
     * Every lead alert goes to the seller on each of these. WHATSAPP (BE3-20) is
     * sent only to sellers with a stored WhatsApp opt-in and while WhatsApp is
     * on; notification-service decides and logs the rest as SKIPPED.
     */
    static final List<String> SELLER_ALERT_CHANNELS = List.of(CHANNEL_IN_APP, "EMAIL", "SMS", "WHATSAPP");
    /** Where the alert opens: the seller's CRM, a site path (never an absolute URL). */
    static final String CRM_PATH = "/dashboard/leads";

    private final OutboxRecorder outbox;

    public LeadEvents(OutboxRecorder outbox) {
        this.outbox = outbox;
    }

    public void created(Lead lead) {
        outbox.record(Topics.LEAD, EventTypes.LEAD_CREATED, lead.getListing().getId().toString(), 0,
                payload(lead));
        alertSeller(lead, TEMPLATE_NEW, "lead:" + lead.getId() + ":owner");
    }

    /**
     * A first reveal of the seller's number (BE3-03): the lead, carrying the
     * promotion token it arrived with, and {@code lead.contact_revealed} to the
     * seller. The seeker's number is in the seller's alert only, never in the event.
     */
    public void revealed(Lead lead) {
        outbox.record(Topics.LEAD, EventTypes.LEAD_CREATED, lead.getListing().getId().toString(), 0,
                payload(lead));
        alertSeller(lead, TEMPLATE_CONTACT_REVEALED, "lead:" + lead.getId() + ":revealed");
    }

    public void updated(Lead lead) {
        outbox.record(Topics.LEAD, EventTypes.LEAD_UPDATED, lead.getListing().getId().toString(), 0,
                payload(lead));
    }

    /**
     * The seeker's receipt for an enquiry (BE3-17, F-32): sent to a signed-in
     * seeker only (an anonymous one has no account to send it to), with the
     * listing's place and link and the safety tip in the template. Nothing about
     * the seller, and not the seller's own title (review B3-W2-2): the home is
     * named by where it is.
     */
    public void enquirySent(Lead lead) {
        if (lead.getSeekerId() == null) {
            return;
        }
        ListingRef listing = lead.getListing();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("leadId", lead.getId().toString());
        params.put("listingId", listing.getId().toString());
        String locality = listing.getLocalityName() == null ? null : listing.getLocalityName().strip();
        params.put("listingTitle", locality == null || locality.isEmpty() ? "Home" : "Home in " + locality);
        if (listing.getCity() != null) {
            params.put("city", listing.getCity());
        }
        if (listing.getRef() != null) {
            params.put("ref", listing.getRef());
            params.put("url", "/properties/" + listing.getRef());
        }
        String key = "lead:" + lead.getId() + ":enquiry_sent";
        for (String channel : SEEKER_RECEIPT_CHANNELS) {
            outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, lead.getId().toString(), 0,
                    new NotificationRequested(CHANNEL_IN_APP.equals(channel) ? key
                            : key + ":" + channel.toLowerCase(Locale.ROOT), TEMPLATE_ENQUIRY_SENT,
                            lead.getSeekerId(), null, channel, params));
        }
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
        ListingRef listing = lead.getListing();
        return new LeadEvent(lead.getId(), listing.getId(), listing.getOwnerId(), lead.getSeekerId(),
                lead.getStatus().name(), listing.getTitle(), listing.getCity(), lead.getCreatedAt(),
                lead.getFirstRespondedAt(), lead.getVersion(), lead.getSource(), lead.isPhoneVerified(),
                lead.getPromotionToken());
    }

    /**
     * One command per channel. IN_APP keeps the key it had before email and SMS
     * were added, so a request replayed across that upgrade is not shown twice;
     * the others add the channel, since a key is unique across all channels.
     */
    private void alertSeller(Lead lead, String template, String dedupeKey) {
        Map<String, String> params = sellerAlertParams(lead);
        for (String channel : SELLER_ALERT_CHANNELS) {
            String key = CHANNEL_IN_APP.equals(channel) ? dedupeKey
                    : dedupeKey + ":" + channel.toLowerCase(Locale.ROOT);
            outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, lead.getId().toString(), 0,
                    new NotificationRequested(key, template, lead.getListing().getOwnerId(), null, channel,
                            params));
        }
    }

    /** {@link #params} plus who the buyer is, for the seller's own alert only. */
    static Map<String, String> sellerAlertParams(Lead lead) {
        Map<String, String> params = params(lead);
        String name = lead.getName() == null ? "" : lead.getName().strip();
        params.put("leadName", name.isEmpty() ? "A buyer" : name);
        if (lead.getPhone() != null && !lead.getPhone().isBlank()) {
            params.put("leadPhone", lead.getPhone().strip());
        }
        if (lead.getMessage() != null && !lead.getMessage().isBlank()) {
            params.put("message", lead.getMessage().strip());
        }
        return params;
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
        params.put("url", CRM_PATH);
        return params;
    }
}
