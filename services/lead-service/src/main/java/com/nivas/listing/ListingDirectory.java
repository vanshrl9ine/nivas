package com.nivas.listing;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.NotFoundException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.contracts.events.ListingSnapshot;

/**
 * Answers "may this listing be enquired about, and who owns it?".
 *
 * <p>The replica answers almost always. The synchronous fallback exists for the
 * one gap the event stream leaves: a listing published a moment ago whose event
 * has not been consumed yet (or a replica rebuilt from nothing). Turning that
 * buyer away would lose the most valuable lead a fresh listing gets.
 *
 * <p>The fallback must not degrade to "accept": a lead against a listing we
 * cannot see would have no owner to route it to. So when listing-service is
 * down the enquiry is refused with a 503, which tells the client to retry.
 */
@Component
public class ListingDirectory {

    private static final Logger log = LoggerFactory.getLogger(ListingDirectory.class);
    private static final String LISTING = "listing";

    private final ListingRefRepository listings;
    private final ServiceClients clients;
    private final TransactionTemplate transactions;

    public ListingDirectory(ListingRefRepository listings, ServiceClients clients, TransactionTemplate transactions) {
        this.listings = listings;
        this.clients = clients;
        this.transactions = transactions;
    }

    /**
     * Must be called outside a transaction: the fallback is a network call, and
     * holding a pooled connection across it would let a slow listing-service
     * drain the pool.
     *
     * @throws NotFoundException           if the listing does not exist or is not live
     * @throws ServiceUnavailableException if it is unknown here and listing-service is unreachable
     */
    public ListingRef requireEnquirable(UUID listingId) {
        ListingRef listing = listings.findById(listingId).orElseGet(() -> fetchAndReplicate(listingId));
        // Enquiring about a draft or an archived listing makes no sense and is a
        // common shape for scraping probes.
        if (!listing.isEnquirable()) {
            throw NotFoundException.of("Listing", listingId);
        }
        return listing;
    }

    private ListingRef fetchAndReplicate(UUID listingId) {
        ListingSnapshot snapshot = fetch(listingId)
                // A snapshot without owner or status cannot be routed or checked.
                .filter(s -> s.ownerId() != null && s.status() != null)
                .orElseThrow(() -> NotFoundException.of("Listing", listingId));
        log.info("Listing {} not yet replicated; filled from listing-service (v{})", listingId, snapshot.version());
        return transactions.execute(status -> {
            listings.upsert(snapshot);
            // Re-read rather than build from the snapshot: if the consumer wrote
            // a newer version in the meantime, that is the one to trust.
            return listings.findById(listingId).orElseThrow();
        });
    }

    /** Empty on 404; any other failure is "listing-service is unavailable". */
    Optional<ListingSnapshot> fetch(UUID listingId) {
        try {
            // exchange() instead of retrieve(): a 404 is an answer, not a fault,
            // and must not count towards opening the circuit breaker. A scraper
            // probing random ids would otherwise trip it for real buyers.
            return clients.call(LISTING, () -> clients.forService(LISTING).get()
                    .uri("/internal/listings/{id}", listingId)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() == 404) {
                            return Optional.<ListingSnapshot>empty();
                        }
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw new IllegalStateException("listing-service answered " + response.getStatusCode());
                        }
                        return Optional.ofNullable(response.bodyTo(ListingSnapshot.class));
                    }));
        } catch (RuntimeException ex) {
            log.warn("Could not look up listing {} in listing-service: {}", listingId, ex.toString());
            throw new ServiceUnavailableException(
                    "Enquiries for this listing cannot be accepted right now. Try again shortly.");
        }
    }
}
