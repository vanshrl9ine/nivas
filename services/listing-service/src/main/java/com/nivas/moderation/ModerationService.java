package com.nivas.moderation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.ListingNotFoundException;
import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.PropertyService;
import com.nivas.catalog.domain.Property;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.ConflictException;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

/**
 * Moderator decisions on listings (F-25, BE1-15, DEC-08). Every action writes
 * its {@code moderation_audit} row in the same transaction, and the people
 * affected are told through the outbox: the seller on a takedown, signed-in
 * reporters on any outcome of their report.
 */
@Service
public class ModerationService {

    static final String TEMPLATE_TAKEDOWN = "moderation.takedown";
    static final String TEMPLATE_OUTCOME = "moderation.report_outcome";
    /** Site paths, never absolute URLs (as for every listing notice). */
    static final String POLICY_PATH = "/listing-policy";
    static final String APPEAL_PATH = "/grievances";

    private static final Logger log = LoggerFactory.getLogger(ModerationService.class);

    public record AdminListing(UUID id, String status) {
    }

    private final PropertyRepository properties;
    private final PropertyService propertyService;
    private final ListingReports reports;
    private final ListingFlags flags;
    private final ModerationAudit audit;
    private final ModerationQueue queue;
    private final OutboxRecorder outbox;
    private final Clock clock;
    private final Duration ackSla;
    private final com.nivas.media.ListingMedia media;
    private final com.nivas.media.MediaAttachments attachments;

    public ModerationService(PropertyRepository properties, PropertyService propertyService, ListingReports reports,
            ListingFlags flags, ModerationAudit audit, ModerationQueue queue, OutboxRecorder outbox, Clock clock,
            @Value("${nivas.moderation.report-ack-sla:PT24H}") Duration ackSla,
            com.nivas.media.ListingMedia media, com.nivas.media.MediaAttachments attachments) {
        this.media = media;
        this.attachments = attachments;
        this.properties = properties;
        this.propertyService = propertyService;
        this.reports = reports;
        this.flags = flags;
        this.audit = audit;
        this.queue = queue;
        this.outbox = outbox;
        this.clock = clock;
        this.ackSla = ackSla;
    }

    @Transactional(readOnly = true)
    public PageResponse<ModerationQueue.Item> queue(ModerationQueue.Type type, int page, int size) {
        long total = queue.count(type);
        int pages = (int) ((total + size - 1) / size);
        return new PageResponse<>(queue.page(type, page * size, size, clock.instant(), ackSla), page, size, total,
                pages, page + 1 < pages);
    }

    /** "I am on it": stops the overdue clock for the listing's open reports and flags. */
    @Transactional
    public void acknowledge(UUID listingId, UUID adminId) {
        Property listing = load(listingId);
        Instant now = clock.instant();
        reports.acknowledge(listingId, now);
        flags.acknowledge(listingId, now);
        audit.record(listing.getId(), adminId, ModerationAudit.Action.ACKNOWLEDGE, null, null, now);
    }

    @Transactional
    public AdminListing takedown(UUID listingId, UUID adminId, TakedownReason reason, String note) {
        Property listing = load(listingId);
        Instant now = clock.instant();
        propertyService.moderate(listing, property -> property.takeDown(reason.name(), now));
        List<UUID> reporters = reports.resolve(listingId, ReportStatus.ACTIONED, now);
        flags.resolve(listingId, now);
        // B1-W2-6: the photos stop being the listing's; for a legal request or
        // prohibited content their public files go at once.
        boolean purge = reason == TakedownReason.LEGAL_REQUEST || reason == TakedownReason.PROHIBITED_CONTENT;
        int photos = media.release(listingId, purge);
        audit.record(listingId, adminId, ModerationAudit.Action.TAKEDOWN, reason.name(),
                withMediaNote(note, photos, purge), now);

        Map<String, String> params = params(listing);
        params.put("reasonCode", reason.name());
        params.put("reason", reason.text());
        params.put("policyUrl", POLICY_PATH);
        params.put("appealUrl", APPEAL_PATH);
        notify(listing, listing.getOwnerId(), TEMPLATE_TAKEDOWN, "takedown:" + now.toEpochMilli(), params);
        // B1-W2-7: the contract sends a takedown by email as well, so a seller who
        // never opens the dashboard still learns of it and of the appeal route.
        notify(listing, listing.getOwnerId(), TEMPLATE_TAKEDOWN, "takedown:" + now.toEpochMilli() + ":email",
                params, "EMAIL");
        tellReporters(listing, reporters, "ACTION_TAKEN", "Action taken", now);
        log.info("Listing {} taken down ({})", listingId, reason);
        return new AdminListing(listingId, listing.getStatus().name());
    }

    @Transactional
    public AdminListing restore(UUID listingId, UUID adminId) {
        Property listing = load(listingId);
        if (listing.getTakedownReason() == null && !listing.isHeldForReview()) {
            throw new ConflictException("This listing was not taken down or held for review");
        }
        Instant now = clock.instant();
        media.dropDeleted(listing);
        propertyService.restore(listing);
        attachments.attached(listing);
        // Restoring a listing that reports hid means those reports were not founded:
        // left open, a single further report would hide it again at once.
        List<UUID> reporters = reports.resolve(listingId, ReportStatus.DISMISSED, now);
        flags.resolve(listingId, now);
        audit.record(listingId, adminId, ModerationAudit.Action.RESTORE, null, null, now);
        tellReporters(listing, reporters, "NO_ACTION", "No action", now);
        log.info("Listing {} restored to {}", listingId, listing.getStatus());
        return new AdminListing(listingId, listing.getStatus().name());
    }

    /**
     * The reports were not founded: close them and tell signed-in reporters. A
     * live listing is left as it is; one the reports had hidden goes back live
     * and its seller is told (review B1-W2-5), or it would stay hidden and out
     * of every queue.
     */
    @Transactional
    public void dismiss(UUID listingId, UUID adminId, String note) {
        Property listing = load(listingId);
        Instant now = clock.instant();
        List<UUID> reporters = reports.resolve(listingId, ReportStatus.DISMISSED, now);
        audit.record(listingId, adminId, ModerationAudit.Action.DISMISS, null, note, now);
        if (listing.isHeldForReview()) {
            propertyService.restore(listing);
            audit.record(listingId, adminId, ModerationAudit.Action.RESTORE, null, null, now);
            Map<String, String> params = params(listing);
            params.put("outcome", "NO_ACTION");
            params.put("outcomeText", "No action");
            notify(listing, listing.getOwnerId(), TEMPLATE_OUTCOME, "outcome:" + listing.getOwnerId() + ":"
                    + now.toEpochMilli(), params);
            log.info("Listing {} is released from its hold ({}): its reports were dismissed", listingId,
                    listing.getStatus());
        }
        tellReporters(listing, reporters, "NO_ACTION", "No action", now);
    }

    @Transactional(readOnly = true)
    public List<ModerationAudit.Entry> audit(UUID listingId, int page, int size) {
        load(listingId);
        return audit.of(listingId, page * size, size);
    }

    private Property load(UUID listingId) {
        return properties.findById(listingId)
                .orElseThrow(() -> new ListingNotFoundException("No listing with id " + listingId));
    }

    private void tellReporters(Property listing, List<UUID> reporters, String outcome, String outcomeText,
            Instant at) {
        for (UUID reporter : reporters) {
            Map<String, String> params = params(listing);
            params.put("outcome", outcome);
            params.put("outcomeText", outcomeText);
            notify(listing, reporter, TEMPLATE_OUTCOME, "outcome:" + reporter + ":" + at.toEpochMilli(), params);
        }
    }

    private static Map<String, String> params(Property listing) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("listingId", listing.getId().toString());
        params.put("listingTitle", listing.getTitle());
        params.put("url", "/dashboard/listings/" + listing.getId());
        return params;
    }

    private void notify(Property listing, UUID recipient, String template, String key, Map<String, String> params) {
        notify(listing, recipient, template, key, params, "IN_APP");
    }

    private void notify(Property listing, UUID recipient, String template, String key, Map<String, String> params,
            String channel) {
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, listing.getId().toString(), 0,
                new NotificationRequested("listing:" + listing.getId() + ":" + key, template, recipient, null,
                        channel, params));
    }

    private static String withMediaNote(String note, int photos, boolean purged) {
        if (photos == 0) {
            return note;
        }
        String media = purged ? photos + " photo(s) removed from public storage"
                : photos + " photo(s) taken off; deleted after the grace period";
        if (note == null || note.isBlank()) {
            return media;
        }
        String suffix = " [" + media + "]";
        // The column holds 1000 characters; the moderator's note gives way.
        return note.length() + suffix.length() <= 1000 ? note + suffix
                : note.substring(0, 1000 - suffix.length()) + suffix;
    }
}
