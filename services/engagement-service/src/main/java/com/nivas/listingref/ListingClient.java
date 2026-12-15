package com.nivas.listingref;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.contracts.events.ListingSnapshot;

/**
 * listing-service's internal API, for the rare read the event stream has not
 * answered yet.
 *
 * <p>Used only when a buyer saves a listing the replica has never seen — a
 * listing published a moment ago, or a replica rebuilt from an empty topic. The
 * steady state is the event stream (ADR 0008, rule 2); this is a read-through,
 * not a second source of truth.
 */
@Component
public class ListingClient {

    static final String SERVICE = "listing";

    private final ServiceClients clients;

    public ListingClient(ServiceClients clients) {
        this.clients = clients;
    }

    public Lookup snapshot(UUID id) {
        try {
            ListingSnapshot snapshot = clients.call(SERVICE, () -> clients.forService(SERVICE).get()
                    .uri("/internal/listings/{id}", id)
                    .retrieve()
                    .body(ListingSnapshot.class));
            return new Lookup(Optional.ofNullable(snapshot), true);
        } catch (HttpClientErrorException.NotFound ex) {
            return new Lookup(Optional.empty(), true);
        } catch (RuntimeException ex) {
            return new Lookup(Optional.empty(), false);
        }
    }

    /**
     * @param answered false when listing-service could not be asked at all, which
     *                 is different from "it said there is no such listing"
     */
    public record Lookup(Optional<ListingSnapshot> snapshot, boolean answered) {
    }
}
