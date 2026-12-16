package com.nivas.lead;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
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
import com.nivas.lead.domain.LeadStatus;
import com.nivas.lead.dto.LeadDtos.CreateLeadRequest;
import com.nivas.lead.dto.LeadDtos.LeadResponse;
import com.nivas.lead.dto.LeadDtos.SentEnquiryResponse;
import com.nivas.listing.ListingDirectory;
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

    /**
     * Records an enquiry, or returns the one it duplicates.
     *
     * <p>Two kinds of duplicate are caught. A retry of the same request (same
     * idempotency key, same person, same listing) is enforced by a partial unique index, not by a
     * check-then-insert: two concurrent retries would both pass a pre-check and
     * both insert. A repeat enquiry from the same person about the same listing
     * within the dedupe window is caught under an advisory lock; see {@link LeadDedupe}.
     *
     * <p>Deliberately not {@code @Transactional}: the listing check may call
     * listing-service, and that must not happen while holding a connection.
     */
    public Lead create(UUID listingId, CreateLeadRequest request, AppUserPrincipal principal,
            String idempotencyKey) {

        // The key is scoped to (listing, person): the same key from someone
        // else, or about another listing, is a different request (API-6).
        UUID seekerId = principal == null ? null : principal.getId();
        String naturalKey = LeadDedupe.naturalKey(seekerId, request.phone());
        if (idempotencyKey != null) {
            Optional<Lead> existing = leadRepository.findByListingIdAndDedupeKeyAndIdempotencyKey(listingId,
                    naturalKey, idempotencyKey);
            if (existing.isPresent()) {
                return existing.get();
            }
        }

        ListingRef listing = listingDirectory.requireEnquirable(listingId);
        if (LeadAccess.isOwner(listing, principal)) {
            // It would only inflate the seller's own lead numbers.
            throw new BadRequestException("You cannot send an enquiry about your own listing");
        }

        try {
            return transactions.execute(status -> insertUnlessDuplicate(listing, seekerId, naturalKey, request,
                    idempotencyKey));
        } catch (DataIntegrityViolationException ex) {
            // Lost the race against a concurrent retry with the same key. The
            // other request already created it, so return that one. Looked up
            // after the failed transaction has rolled back: inside it, Postgres
            // would refuse any further statement.
            if (idempotencyKey != null) {
                return leadRepository.findByListingIdAndDedupeKeyAndIdempotencyKey(listingId, naturalKey,
                        idempotencyKey).orElseThrow(() -> ex);
            }
            throw ex;
        }
    }

    private Lead insertUnlessDuplicate(ListingRef listing, UUID seekerId, String naturalKey,
            CreateLeadRequest request, String idempotencyKey) {
        // Serialises submissions for this (listing, person) only, and is released
        // at commit, so the second of two simultaneous taps sees the first's row.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> null,
                LeadDedupe.lockName(listing.getId(), naturalKey));

        Instant since = clock.instant().minus(properties.dedupeWindow());
        Optional<Lead> duplicate = leadRepository
                .findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(listing.getId(), naturalKey,
                        since);
        if (duplicate.isPresent()) {
            log.info("Enquiry for listing {} folded into existing lead {}", listing.getId(),
                    duplicate.get().getId());
            return duplicate.get();
        }

        // Re-read inside the transaction so the event carries the replica as committed.
        ListingRef current = listings.findById(listing.getId()).orElse(listing);
        Lead lead = new Lead(current, seekerId, request.name().trim(), request.email().trim(),
                request.phone().trim(), request.message(), clientLabel(request.source()), idempotencyKey,
                naturalKey)
                // phoneVerified for enquiries arrives with F-28 (BE3-13).
                .attributed(LeadEvent.Source.ENQUIRY, false, PromotionTokens.check(request.promotionToken()));
        Lead saved = leadRepository.saveAndFlush(lead);
        events.created(saved);
        log.info("Lead {} captured for listing {}", saved.getId(), listing.getId());
        return saved;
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

    /** What the caller has asked about, for "You enquired on ..." on the listing page. */
    @Transactional(readOnly = true)
    public PageResponse<SentEnquiryResponse> listSentBy(UUID seekerId, Pageable pageable) {
        return PageResponse.from(leadRepository.findBySeekerId(seekerId, pageable), SentEnquiryResponse::from);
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
