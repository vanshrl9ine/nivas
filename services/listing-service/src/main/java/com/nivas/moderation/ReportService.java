package com.nivas.moderation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.ListingNotFoundException;
import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.PropertyService;
import com.nivas.catalog.domain.Property;
import com.nivas.common.PageResponse;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.seller.SellerProfile;
import com.nivas.seller.SellerProfileRepository;

/**
 * Visitor reports on live listings (F-24, BE1-11).
 *
 * <p>Anyone may report; a report is never a verdict. A listing is hidden
 * automatically only when {@value #AUTO_HIDE_REPORTERS} different signed-in
 * people with a verified phone report it within {@link #WINDOW} (DEC-15):
 * anonymous reports are cheap to fake, so they only move the listing up the
 * moderators' queue. Hiding sends the listing back to review (404 publicly, out
 * of search) and tells the seller; a moderator decides what happens next.
 */
@Service
public class ReportService {

    static final Duration WINDOW = Duration.ofDays(7);
    static final int AUTO_HIDE_REPORTERS = 3;
    static final String TEMPLATE_RECEIVED = "moderation.report_received";

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    private final ListingReports reports;
    private final PropertyRepository properties;
    private final PropertyService propertyService;
    private final SellerProfileRepository profiles;
    private final OutboxRecorder outbox;
    private final Clock clock;

    public ReportService(ListingReports reports, PropertyRepository properties, PropertyService propertyService,
            SellerProfileRepository profiles, OutboxRecorder outbox, Clock clock) {
        this.reports = reports;
        this.properties = properties;
        this.propertyService = propertyService;
        this.profiles = profiles;
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * @param userId the signed-in reporter, or null
     * @throws ListingNotFoundException          unless the listing is live
     * @throws ReportProblems.AlreadyReported    a repeat from the same user or browser within the window
     */
    @Transactional
    public void report(UUID listingId, ReportReason reason, String details, UUID reporterKey, UUID userId) {
        reports.lockListing(listingId);
        Property listing = properties.findById(listingId)
                .filter(property -> property.getStatus() == PropertyStatus.ACTIVE)
                .orElseThrow(() -> new ListingNotFoundException("This listing is no longer available"));
        Instant now = clock.instant();
        Instant since = now.minus(WINDOW);
        if (reports.reportedSince(listingId, userId, reporterKey, since)) {
            throw new ReportProblems.AlreadyReported();
        }
        boolean verified = userId != null
                && profiles.findById(userId).map(SellerProfile::isPhoneVerified).orElse(false);
        reports.insert(listingId, reason, details == null || details.isBlank() ? null : details.strip(), userId,
                reporterKey, verified, now);

        if (verified && !userId.equals(listing.getOwnerId())
                && reports.verifiedReporters(listingId, listing.getOwnerId(), since) >= AUTO_HIDE_REPORTERS) {
            propertyService.holdForReview(listing);
            tellSeller(listing);
            log.info("Listing {} hidden for review after reports from {} verified reporters", listingId,
                    AUTO_HIDE_REPORTERS);
        }
    }

    @Transactional(readOnly = true)
    public PageResponse<ListingReport> page(ReportStatus status, int page, int size) {
        long total = reports.count(status);
        int pages = (int) ((total + size - 1) / size);
        return new PageResponse<>(reports.page(status, page * size, size), page, size, total, pages,
                page + 1 < pages);
    }

    private void tellSeller(Property listing) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("listingId", listing.getId().toString());
        params.put("listingTitle", listing.getTitle());
        // A site path, never an absolute URL (as for every listing notice).
        params.put("url", "/dashboard/listings/" + listing.getId());
        String dedupeKey = "listing:" + listing.getId() + ":report_received:"
                + listing.getHeldForReviewAt().toEpochMilli();
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, listing.getId().toString(), 0,
                new NotificationRequested(dedupeKey, TEMPLATE_RECEIVED, listing.getOwnerId(), null, "IN_APP",
                        params));
    }
}
