package com.nivas.listing;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.NotFoundException;
import com.nivas.common.exception.ServiceUnavailableException;

/**
 * listing-service's {@code GET /internal/listings/{id}/contact} (§3.13, BE1-16):
 * what a contact reveal may show about where the listing is. Never cached and
 * never replicated: the private address stays in listing-service and is read
 * only at the moment a verified buyer reveals.
 */
@Component
public class ListingContactClient {

    private static final Logger log = LoggerFactory.getLogger(ListingContactClient.class);
    private static final String LISTING = "listing";
    /** Its own breaker: a failing contact lookup must not stop enquiries (which use "listing"). */
    static final String BREAKER = "listing-contact";

    /** §3.13 body. {@code addressLine}/{@code pincode} are the private address; shown only when PRIVATE. */
    public record ListingContact(UUID ownerId, String status, String contactPreference, String addressVisibility,
            String addressLine, String pincode) {

        /** F-46 (BE3-21): the seller takes enquiries only and never shows a number. */
        public boolean enquiriesOnly() {
            return "ENQUIRY_ONLY".equalsIgnoreCase(contactPreference);
        }

        public boolean privateAddress() {
            return "PRIVATE".equalsIgnoreCase(addressVisibility) && addressLine != null && !addressLine.isBlank();
        }

        /** The address never reaches a log line through this record. */
        @Override
        public String toString() {
            return "ListingContact[status=" + status + ", addressVisibility=" + addressVisibility + "]";
        }
    }

    private final ServiceClients clients;

    public ListingContactClient(ServiceClients clients) {
        this.clients = clients;
    }

    /**
     * @throws NotFoundException           if listing-service does not know the listing
     * @throws ServiceUnavailableException on any other failure: a reveal fails closed
     */
    public ListingContact contact(UUID listingId) {
        Optional<ListingContact> found;
        try {
            // exchange(): a 404 is an answer and must not count towards opening the breaker.
            found = clients.call(BREAKER, () -> clients.forService(LISTING).get()
                    .uri("/internal/listings/{id}/contact", listingId)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() == 404) {
                            return Optional.<ListingContact>empty();
                        }
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw new IllegalStateException("listing-service answered " + response.getStatusCode());
                        }
                        return Optional.ofNullable(response.bodyTo(ListingContact.class));
                    }));
        } catch (RuntimeException ex) {
            log.warn("Could not look up the contact details of listing {}: {}", listingId, ex.toString());
            throw new ServiceUnavailableException("Contact details cannot be shown right now. Try again shortly.");
        }
        return found.orElseThrow(() -> NotFoundException.of("Listing", listingId));
    }
}
