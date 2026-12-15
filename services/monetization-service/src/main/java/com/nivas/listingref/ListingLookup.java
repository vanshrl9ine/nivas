package com.nivas.listingref;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.contracts.events.ListingSnapshot;

/**
 * Finds a listing for checkout: the replica first, listing-service second.
 *
 * <p>The fallback covers one real case — a seller who publishes a listing and
 * buys a boost for it seconds later, before {@code listing.changed} has been
 * consumed. The fetched snapshot is written into the replica through the same
 * version check, so it can never roll the replica back.
 *
 * <p>Checkout is not optional enrichment, so a failed fallback is surfaced as
 * 503 rather than guessed around; serving placements never calls out at all.
 */
@Component
public class ListingLookup {

    private static final Logger log = LoggerFactory.getLogger(ListingLookup.class);

    private final ListingRefRepository listings;
    private final ObjectProvider<ServiceClients> clients;

    public ListingLookup(ListingRefRepository listings, ObjectProvider<ServiceClients> clients) {
        this.listings = listings;
        this.clients = clients;
    }

    @Transactional
    public Optional<ListingRef> find(UUID listingId) {
        Optional<ListingRef> local = listings.findById(listingId);
        if (local.isPresent()) {
            return local;
        }
        ServiceClients serviceClients = clients.getIfAvailable();
        if (serviceClients == null) {
            return Optional.empty();
        }
        ListingSnapshot snapshot;
        try {
            snapshot = serviceClients.call("listing", () -> serviceClients.forService("listing").get()
                    .uri("/internal/listings/{id}", listingId)
                    .retrieve()
                    .body(ListingSnapshot.class));
        } catch (HttpClientErrorException.NotFound ex) {
            return Optional.empty();
        } catch (RuntimeException ex) {
            log.warn("Could not fetch listing {} from listing-service: {}", listingId, ex.toString());
            throw new ServiceUnavailableException("Listings cannot be checked right now. Try again shortly.");
        }
        if (snapshot == null || snapshot.ownerId() == null || snapshot.status() == null) {
            return Optional.empty();
        }
        ListingRef ref = new ListingRef(listingId);
        ref.apply(snapshot);
        return Optional.of(listings.save(ref));
    }
}
