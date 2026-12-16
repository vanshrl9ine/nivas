package com.nivas.lead;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.NotFoundException;
import com.nivas.config.LeadProperties;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.lead.domain.Lead;
import com.nivas.lead.domain.LeadNote;
import com.nivas.lead.domain.LeadStatus;
import com.nivas.lead.dto.LeadDtos.CreateLeadRequest;
import com.nivas.lead.dto.LeadDtos.LeadCount;
import com.nivas.lead.dto.LeadDtos.LeadResponse;
import com.nivas.lead.dto.LeadDtos.MyEnquiry;
import com.nivas.lead.dto.LeadDtos.MyEnquiryListing;
import com.nivas.contact.SellerCard;
import com.nivas.listing.ListingDirectory;
import com.nivas.users.UserContacts;
import com.nivas.verify.LeadVerification;
import com.nivas.listing.ListingRef;
import com.nivas.listing.ListingRefRepository;
import com.nivas.security.AppUserPrincipal;

@Service
public class LeadService {

    private static final Logger log = LoggerFactory.getLogger(LeadService.class);

    private final LeadRepository leadRepository;
    private final ListingDirectory listingDirectory;
    private final ListingRefRepository listings;
    private final LeadEvents events;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final LeadProperties properties;
    private final Clock clock;
    private LeadNoteRepository notes;
    private UserContacts users;

    public LeadService(LeadRepository leadRepository, ListingDirectory listingDirectory,
            ListingRefRepository listings, LeadEvents events, JdbcTemplate jdbc, TransactionTemplate transactions,
            LeadProperties properties, Clock clock) {
        this.leadRepository = leadRepository;
        this.listingDirectory = listingDirectory;
        this.listings = listings;
        this.events = events;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void notes(LeadNoteRepository notes) {
        this.notes = notes;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void users(UserContacts users) {
        this.users = users;
    }

    /** What {@link #create} did: a new lead, a replay of the same request, or a repeat added to an earlier lead. */
    public record Accepted(Lead lead, boolean created, boolean deduplicated, String verificationToken) {

        public Accepted(Lead lead, boolean created, boolean deduplicated) {
            this(lead, created, deduplicated, null);
        }

        Accepted withToken(String token) {
            return new Accepted(lead, created, deduplicated, token);
        }
    }

    /** As {@link #create(UUID, CreateLeadRequest, AppUserPrincipal, String, Runnable)} with no budget to take. */
    public Lead create(UUID listingId, CreateLeadRequest request, AppUserPrincipal principal,
            String idempotencyKey) {
        return create(listingId, request, principal, idempotencyKey, () -> { }).lead();
    }

    /**
     * @param takeBudget the enquiry rate limit, taken only when a new lead is
     *                   about to be written (BE3-05): never for a replay, an
     *                   unknown listing or a repeat enquiry; throws when spent
     */
    public Accepted create(UUID listingId, CreateLeadRequest request, AppUserPrincipal principal,
            String idempotencyKey, Runnable takeBudget) {
        return create(listingId, request, principal, idempotencyKey, takeBudget,
                () -> LeadVerification.Result.UNVERIFIED);
    }

    /**
     * Records an enquiry, or returns the one it duplicates.
     *
     * <p>Two kinds of duplicate are caught. A retry of the same request (same
     * idempotency key, same person, same listing) is enforced by a partial unique index, not by a
     * check-then-insert: two concurrent retries would both pass a pre-check and
     * both insert. A repeat enquiry from the same person about the same listing
     * within the dedupe window is caught under an advisory lock (see
     * {@link LeadDedupe}) and added to the earlier lead as a note (BE3-05).
     *
     * <p>Deliberately not {@code @Transactional}: the listing check may call
     * listing-service, and that must not happen while holding a connection.
     *
     * @param verify F-28 (BE3-13): asked after a replay and an unknown listing are
     *               ruled out and before anything is written, outside the
     *               transaction (it may call otp-service); throws 400
     *               {@code otp_required} / {@code invalid_code}
     */
    public Accepted create(UUID listingId, CreateLeadRequest request, AppUserPrincipal principal,
            String idempotencyKey, Runnable takeBudget, java.util.function.Supplier<LeadVerification.Result> verify) {

        // The key is scoped to (listing, person): the same key from someone
        // else, or about another listing, is a different request (API-6).
        UUID seekerId = principal == null ? null : principal.getId();
        String naturalKey = LeadDedupe.naturalKey(seekerId, request.phone());
        if (idempotencyKey != null) {
            Optional<Lead> existing = leadRepository.findByListingIdAndDedupeKeyAndIdempotencyKey(listingId,
                    naturalKey, idempotencyKey);
            if (existing.isPresent()) {
                return new Accepted(existing.get(), false, false);
            }
        }

        ListingRef listing = listingDirectory.requireEnquirable(listingId);
        if (LeadAccess.isOwner(listing, principal)) {
            // It would only inflate the seller's own lead numbers.
            throw new BadRequestException("You cannot send an enquiry about your own listing");
        }
        // Review B1-W2-3: a deactivated or deleted seller's listings can stay live until
        // listing-service takes them down; they take no enquiries, and answer like a
        // listing that is gone (as a contact reveal does). A seller missing from the
        // replica is not refused: an enquiry shows the buyer nothing of the seller.
        if (users != null && users.find(listing.getOwnerId()).filter(seller -> !seller.enabled()).isPresent()) {
            throw NotFoundException.of("Listing", listingId);
        }

        LeadVerification.Result verified = verify.get();
        try {
            return transactions.execute(status -> insertUnlessDuplicate(listing, seekerId, naturalKey, request,
                    idempotencyKey, takeBudget, verified.phoneVerified()))
                    .withToken(verified.verificationToken());
        } catch (DataIntegrityViolationException ex) {
            // Lost the race against a concurrent retry with the same key. The
            // other request already created it, so return that one. Looked up
            // after the failed transaction has rolled back: inside it, Postgres
            // would refuse any further statement.
            if (idempotencyKey != null) {
                return new Accepted(leadRepository.findByListingIdAndDedupeKeyAndIdempotencyKey(listingId,
                        naturalKey, idempotencyKey).orElseThrow(() -> ex), false, false);
            }
            throw ex;
        }
    }

    private Accepted insertUnlessDuplicate(ListingRef listing, UUID seekerId, String naturalKey,
            CreateLeadRequest request, String idempotencyKey, Runnable takeBudget, boolean phoneVerified) {
        // Serialises submissions for this (listing, person) only, and is released
        // at commit, so the second of two simultaneous taps sees the first's row.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> null,
                LeadDedupe.lockName(listing.getId(), naturalKey));

        Instant since = clock.instant().minus(properties.dedupeWindow());
        Optional<Lead> duplicate = leadRepository
                .findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(listing.getId(), naturalKey,
                        since);
        if (duplicate.isPresent()) {
            return new Accepted(repeat(duplicate.get(), seekerId, request), false, true);
        }
        takeBudget.run();

        // Re-read inside the transaction so the event carries the replica as committed.
        ListingRef current = listings.findById(listing.getId()).orElse(listing);
        Lead lead = new Lead(current, seekerId, request.name().trim(), request.email().trim(),
                request.phone().trim(), request.message(), clientLabel(request.source()), idempotencyKey,
                naturalKey)
                // F-28 (BE3-13): a code, a leadverify token or the account's own verified number.
                .attributed(LeadEvent.Source.ENQUIRY, phoneVerified, PromotionTokens.check(request.promotionToken()));
        Lead saved = leadRepository.saveAndFlush(lead);
        events.created(saved);
        events.enquirySent(saved);
        log.info("Lead {} captured for listing {}", saved.getId(), listing.getId());
        return new Accepted(saved, true, false);
    }

    /**
     * BE3-05: the repeat's message is kept as a note from the enquirer and the
     * lead goes back to NEW, so the seller sees both messages; nothing is lost.
     */
    private Lead repeat(Lead lead, UUID seekerId, CreateLeadRequest request) {
        String message = request.message() == null || request.message().isBlank()
                ? "Enquired again about this listing." : request.message().strip();
        notes.saveAndFlush(LeadNote.fromEnquirer(lead.getId(), seekerId,
                message.length() > 2000 ? message.substring(0, 2000) : message));
        if (lead.reopenForRepeatEnquiry()) {
            lead = leadRepository.saveAndFlush(lead);
            events.updated(lead);
        }
        log.info("Repeat enquiry added to lead {}", lead.getId());
        return lead;
    }

    /**
     * §3.6 counts for the owner's listings among {@code listingIds}; ids the
     * caller does not own (or that are unknown) are left out.
     */
    @Transactional(readOnly = true)
    public Map<UUID, LeadCount> counts(UUID ownerId, Collection<UUID> listingIds) {
        Map<UUID, LeadCount> counts = new LinkedHashMap<>();
        if (listingIds.isEmpty()) {
            return counts;
        }
        UUID[] ids = listingIds.toArray(UUID[]::new);
        jdbc.query("""
                SELECT r.id, count(l.id) AS total, count(l.id) FILTER (WHERE l.status = 'NEW') AS fresh
                FROM listing_ref r LEFT JOIN leads l ON l.listing_id = r.id
                WHERE r.owner_id = ? AND r.id = ANY (?)
                GROUP BY r.id""", rs -> {
            counts.put(rs.getObject("id", UUID.class), new LeadCount(rs.getLong("total"), rs.getLong("fresh")));
        }, ownerId, ids);
        return counts;
    }

    /** The client's own label for its enquiry; informational only (the lead's kind is {@code source}). */
    static String clientLabel(String requested) {
        return requested == null || requested.isBlank() ? null : requested.trim();
    }

    @Transactional(readOnly = true)
    public PageResponse<LeadResponse> listForProperty(UUID listingId, AppUserPrincipal principal,
            Pageable pageable) {
        ListingRef listing = listings.findById(listingId)
                .orElseThrow(() -> NotFoundException.of("Listing", listingId));
        LeadAccess.requireCanSeeLeads(listing, principal);

        Page<Lead> page = leadRepository.findByListingIdOrderByCreatedAtDesc(listingId, pageable);
        return PageResponse.from(page, LeadResponse::from);
    }

    /** The owner's whole inbox, across every listing they own. */
    @Transactional(readOnly = true)
    public PageResponse<LeadResponse> listForOwner(UUID ownerId, Pageable pageable) {
        return PageResponse.from(leadRepository.findByOwnerId(ownerId, pageable), LeadResponse::from);
    }

    static final int MY_ENQUIRIES_LIMIT = 100;

    /**
     * §3.6 (BE3-14): the caller's enquiries and reveals, newest first (the latest
     * {@value #MY_ENQUIRIES_LIMIT}). A reveal carries the seller's number only
     * while it is still their verified phone and the account is enabled.
     */
    @Transactional(readOnly = true)
    public List<MyEnquiry> myEnquiries(UUID seekerId) {
        return leadRepository.findBySeekerId(seekerId, PageRequest.of(0, MY_ENQUIRIES_LIMIT)).stream()
                .map(lead -> {
                    boolean reveal = lead.isContactReveal();
                    String phone = reveal ? users.find(lead.getListing().getOwnerId())
                            .filter(UserContacts.UserContact::enabled)
                            .filter(UserContacts.UserContact::hasVerifiedPhone)
                            .map(contact -> SellerCard.e164(contact.phone())).orElse(null) : null;
                    return new MyEnquiry(lead.getId(), reveal ? "CONTACT_REVEAL" : "ENQUIRY", lead.getCreatedAt(),
                            reveal ? null : lead.getMessage(), MyEnquiryListing.from(lead.getListing()), phone);
                })
                .toList();
    }

    @Transactional
    public LeadResponse updateStatus(UUID leadId, LeadStatus status, AppUserPrincipal principal) {
        Lead lead = leadRepository.findWithListing(leadId)
                .orElseThrow(() -> NotFoundException.of("Lead", leadId));
        LeadAccess.requireCanSeeLeads(lead.getListing(), principal);

        boolean changed = lead.moveTo(status);
        // Only the owner acting counts as a response; an admin marking spam does not.
        if (status != LeadStatus.NEW && LeadAccess.isOwner(lead.getListing(), principal)) {
            changed |= lead.markResponded(clock.instant());
        }
        if (changed) {
            lead = leadRepository.saveAndFlush(lead);
            events.updated(lead);
        }
        return LeadResponse.from(lead);
    }
}
