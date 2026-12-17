package com.nivas.contact;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.common.exception.NotFoundException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.contact.ContactRevealDtos.Address;
import com.nivas.contact.ContactRevealDtos.ContactRevealResponse;
import com.nivas.contact.ContactRevealDtos.Seller;
import com.nivas.contact.ContactRevealErrors.ListingNotFound;
import com.nivas.contact.ContactRevealErrors.OwnListing;
import com.nivas.contact.ContactRevealErrors.PhoneVerificationRequired;
import com.nivas.contact.ContactRevealErrors.SellerEnquiriesOnly;
import com.nivas.contact.ContactRevealErrors.TemporarilyUnavailable;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.lead.LeadEvents;
import com.nivas.lead.LeadRepository;
import com.nivas.lead.PromotionTokens;
import com.nivas.lead.domain.Lead;
import com.nivas.listing.ListingContactClient;
import com.nivas.listing.ListingContactClient.ListingContact;
import com.nivas.listing.ListingDirectory;
import com.nivas.listing.ListingRef;
import com.nivas.listing.ListingRefRepository;
import com.nivas.users.UserContacts;
import com.nivas.users.UserContacts.UserContact;
import com.nivas.users.VerifiedPhones;

/**
 * Contact reveal (§3.5, DEC-01): a signed-in user with a verified phone sees
 * the seller's number, and the seller gets a lead.
 *
 * <p>Order of checks: the caller's own verification first (it costs nothing and
 * answers most refusals), then the listing, then the seller. A repeat reveal of
 * the same listing within 30 days is answered from the record, costs no quota
 * and creates no lead; only a counted reveal takes from the limits (10 an hour,
 * 30 a day per user).
 *
 * <p>Neither number is ever logged: log lines carry ids only.
 */
@Service
public class ContactRevealService {

    static final Duration FREE_REPEAT_WINDOW = Duration.ofDays(30);
    static final int HOURLY_LIMIT = 10;
    static final int DAILY_LIMIT = 30;
    /** The dedupe key of reveal leads: apart from "u:" enquiries, so an enquiry is never folded into a reveal. */
    static final String DEDUPE_PREFIX = "r:";

    private static final Logger log = LoggerFactory.getLogger(ContactRevealService.class);

    private final UserContacts users;
    private final ListingDirectory listingDirectory;
    private ListingContactClient contacts;
    private VerifiedPhones verifiedPhones;

    /** BE3-15; set by Spring (setter, so the reveal's constructor keeps its shape). */
    @org.springframework.beans.factory.annotation.Autowired
    void contacts(ListingContactClient contacts) {
        this.contacts = contacts;
    }

    /** DEC-108 b; set by Spring, as {@link #contacts}. */
    @org.springframework.beans.factory.annotation.Autowired
    void verifiedPhones(VerifiedPhones verifiedPhones) {
        this.verifiedPhones = verifiedPhones;
    }
    private final ListingRefRepository listings;
    private final ContactReveals reveals;
    private final LeadRepository leads;
    private final LeadEvents events;
    private final RateLimiter rateLimiter;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public ContactRevealService(UserContacts users, ListingDirectory listingDirectory, ListingRefRepository listings,
            ContactReveals reveals, LeadRepository leads, LeadEvents events, RateLimiter rateLimiter,
            TransactionTemplate transactions, Clock clock) {
        this.users = users;
        this.listingDirectory = listingDirectory;
        this.listings = listings;
        this.reveals = reveals;
        this.leads = leads;
        this.events = events;
        this.rateLimiter = rateLimiter;
        this.transactions = transactions;
        this.clock = clock;
    }

    /** Not {@code @Transactional}: the listing check may call listing-service. */
    public ContactRevealResponse reveal(UUID listingId, UUID userId, String requestedToken) {
        String promotionToken = PromotionTokens.check(requestedToken);
        // DEC-108 b: a "no" from the replica is checked with identity, so a reveal
        // straight after verifying is not refused (W3-QA1-BE3-3).
        UserContact seeker = verified(userId).orElseThrow(PhoneVerificationRequired::new);

        ListingRef listing = liveListing(listingId);
        if (listing.isOwnedBy(userId)) {
            throw new OwnListing();
        }
        UserContact seller = verified(listing.getOwnerId()).orElseGet(() -> {
            // Fails closed: without the seller's record there is nothing true to show.
            UserContact known = users.find(listing.getOwnerId()).orElseThrow(() -> {
                log.warn("Reveal on listing {}: seller {} not in the user replica", listingId, listing.getOwnerId());
                return new TemporarilyUnavailable();
            });
            if (!known.enabled()) {
                throw new ListingNotFound();
            }
            // DEC-64: only the account's current OTP-verified number is shown. No phone,
            // an unverified one or a changed number not yet re-verified all answer
            // like a seller with no phone; checked on repeats too.
            throw new SellerEnquiriesOnly();
        });
        // F-27 (BE3-15): asked before anything is counted, so a failed lookup costs
        // the buyer no quota and gives the seller no lead. Fails closed.
        Address address = address(listingId);

        // Microseconds: what Postgres stores, so a repeat answers the same revealedAt.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant since = now.minus(FREE_REPEAT_WINDOW);
        Optional<Instant> earlier = reveals.revealedSince(userId, listingId, since);
        if (earlier.isPresent()) {
            return answer(listing, seller, earlier.get(), address);
        }

        String subject = userId.toString();
        // Hourly first (B3-W1-4): a reveal the hourly limit refuses must not use up a daily slot.
        rateLimiter.consume("contact-reveal-hour", subject, HOURLY_LIMIT, Duration.ofHours(1));
        rateLimiter.consume("contact-reveal-day", subject, DAILY_LIMIT, Duration.ofDays(1));

        Instant revealedAt = transactions.execute(status -> reveals.claim(userId, listingId, now, since)
                .map(revealId -> {
                    ListingRef current = listings.findById(listingId).orElse(listing);
                    Lead lead = leads.saveAndFlush(new Lead(current, userId, leadName(seeker), seeker.email(),
                            seeker.phone(), null, null, null, DEDUPE_PREFIX + userId)
                            .attributed(LeadEvent.Source.CONTACT_REVEAL, true, promotionToken));
                    reveals.attachLead(revealId, lead.getId());
                    events.revealed(lead);
                    log.info("Contact reveal on listing {} created lead {}", listingId, lead.getId());
                    return now;
                })
                // A concurrent click counted it first: this one is the free repeat.
                .orElseGet(() -> reveals.revealedSince(userId, listingId, since).orElse(now)));
        return answer(listing, seller, revealedAt, address);
    }

    /**
     * The private address, only when the listing keeps it private; null for a public one. Refuses a listing whose
     * seller takes enquiries only (BE3-21).
     */
    private Address address(UUID listingId) {
        ListingContact contact;
        try {
            contact = contacts.contact(listingId);
        } catch (NotFoundException ex) {
            throw new ListingNotFound();
        } catch (ServiceUnavailableException ex) {
            throw new TemporarilyUnavailable();
        }
        // listing-service is the source of truth on status; the replica may lag a takedown.
        if (contact.status() != null && !"ACTIVE".equalsIgnoreCase(contact.status())) {
            throw new ListingNotFound();
        }
        // F-46 (BE3-21): asked on every reveal, repeats included, so switching to
        // enquiries only takes effect at once; enquiries are still accepted.
        if (contact.enquiriesOnly()) {
            throw new SellerEnquiriesOnly();
        }
        return contact.privateAddress() ? new Address(contact.addressLine().strip(), contact.pincode()) : null;
    }

    /** The account with a verified phone; 503 when identity says verified but the replica lags behind. */
    private Optional<UserContact> verified(UUID userId) {
        try {
            return verifiedPhones.find(userId);
        } catch (VerifiedPhones.ReplicaBehind ex) {
            throw new TemporarilyUnavailable();
        }
    }

    private ListingRef liveListing(UUID listingId) {
        try {
            return listingDirectory.requireEnquirable(listingId);
        } catch (NotFoundException ex) {
            throw new ListingNotFound();
        } catch (ServiceUnavailableException ex) {
            throw new TemporarilyUnavailable();
        }
    }

    private static ContactRevealResponse answer(ListingRef listing, UserContact seller, Instant revealedAt,
            Address address) {
        String type = SellerCard.type(listing.getSellerType(), seller);
        String phone = SellerCard.e164(seller.phone());
        return new ContactRevealResponse(phone, SellerCard.display(phone), SellerCard.whatsappUrl(phone),
                new Seller(SellerCard.displayName(seller, type), type), address, revealedAt);
    }

    private static String leadName(UserContact seeker) {
        String name = seeker.fullName() == null ? "" : seeker.fullName().strip();
        return name.isEmpty() ? "Nivas user" : name;
    }
}
