package com.nivas.internal;

import com.nivas.contracts.listing.*;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.catalog.LocalityRepository;
import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.dto.PropertyDtos.LocalityResponse;
import com.nivas.catalog.snapshot.ListingSnapshots;
import com.nivas.common.exception.NotFoundException;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.PropertyStatus;

import io.swagger.v3.oas.annotations.Hidden;

/**
 * Service-to-service reads. Requires a token with {@code scope=internal}
 * (enforced for {@code /internal/**} by the shared security config), never a
 * user token, and is not routed by the gateway.
 *
 * <p>The snapshot walk exists for rebuilds, not for steady state: consumers are
 * kept current by the event stream, and use this only to build a read model
 * from nothing (a new index, a new service, a replay after data loss). It
 * returns the same {@link ListingSnapshot} the events carry, so a consumer has
 * exactly one mapping to maintain.
 */
@Hidden
@RestController
@RequestMapping("/internal")
public class InternalListingController {

    /**
     * The smallest UUID as Postgres orders them: byte by byte, unsigned. Not
     * {@code new UUID(Long.MIN_VALUE, Long.MIN_VALUE)}, the smallest in Java's
     * signed order, which Postgres reads as {@code 80000000-…} — that started
     * the walk halfway, and an index rebuild silently dropped every listing
     * whose id began with 0–7.
     */
    private static final UUID START = new UUID(0L, 0L);
    static final int MAX_PAGE = 500;

    private final PropertyRepository properties;
    private final LocalityRepository localities;
    private final ListingSnapshots snapshots;

    public InternalListingController(PropertyRepository properties, LocalityRepository localities,
            ListingSnapshots snapshots) {
        this.properties = properties;
        this.localities = localities;
        this.snapshots = snapshots;
    }

    /**
     * Keyset page of snapshots ordered by id. Pass the last id of the previous
     * page as {@code after}; an empty {@code items} list means the walk is done.
     *
     * @param searchableOnly true (the default) for live listings only, which is
     *                       what an index rebuild wants
     */
    @GetMapping("/listings/snapshots")
    @Transactional(readOnly = true)
    public SnapshotPage snapshots(@RequestParam(required = false) UUID after,
            @RequestParam(defaultValue = "200") int limit,
            @RequestParam(defaultValue = "true") boolean searchableOnly) {
        var page = PageRequest.of(0, Math.max(1, Math.min(limit, MAX_PAGE)));
        UUID from = after == null ? START : after;
        List<UUID> ids = searchableOnly
                ? properties.findIdsByStatusAfter(PropertyStatus.ACTIVE, from, page)
                : properties.findIdsAfter(from, page);
        List<ListingSnapshot> items = ids.stream()
                .map(id -> properties.findByIdWithDetail(id).orElse(null))
                .filter(java.util.Objects::nonNull)
                .map(snapshots::of)
                .toList();
        UUID next = ids.isEmpty() ? null : ids.getLast();
        return new SnapshotPage(items, next);
    }

    @GetMapping("/listings/{id}")
    @Transactional(readOnly = true)
    public ListingSnapshot listing(@PathVariable UUID id) {
        return properties.findByIdWithDetail(id).map(snapshots::of)
                .orElseThrow(() -> NotFoundException.of("Listing", id));
    }

    /**
     * What a contact reveal may show about where the listing is (§3.13, BE1-16;
     * review B1-W2-2): its owner, status, contact preference, address
     * visibility and the full address line and PIN code. lead-service calls it
     * at the moment a verified buyer reveals, decides what to show (the private
     * address only to that buyer, DEC-64) and never caches it. No phone number:
     * lead-service gets that from identity under its own rules. Service tokens
     * only, like every {@code /internal/**} route.
     */
    @GetMapping("/listings/{id}/contact")
    @Transactional(readOnly = true)
    public ListingContact contact(@PathVariable UUID id) {
        return properties.findById(id).map(ListingContact::of)
                .orElseThrow(() -> NotFoundException.of("Listing", id));
    }

    /** The §3.13 body. */
    public record ListingContact(UUID ownerId, PropertyStatus status, ContactPreference contactPreference,
            AddressVisibility addressVisibility, String addressLine, String pincode) {

        static ListingContact of(com.nivas.catalog.domain.Property property) {
            var location = com.nivas.catalog.PublicLocation.of(property);
            return new ListingContact(property.getOwnerId(), property.getStatus(),
                    ContactPreference.PHONE_AND_ENQUIRY, location.addressVisibility(),
                    blankToNull(property.getAddressLine()), blankToNull(property.getPincode()));
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }

        /** The address never reaches a log line through this record. */
        @Override
        public String toString() {
            return "ListingContact[status=" + status + ", addressVisibility=" + addressVisibility + "]";
        }
    }

    /**
     * The whole locality vocabulary, for search-service's query parser. A few
     * hundred rows that change on release cadence; callers cache it.
     */
    @GetMapping("/localities")
    @Transactional(readOnly = true)
    public List<LocalityResponse> localities() {
        return localities.findAll().stream().map(LocalityResponse::from).toList();
    }

    @GetMapping("/localities/{slug}")
    @Transactional(readOnly = true)
    public LocalityResponse locality(@PathVariable String slug) {
        return localities.findBySlug(slug).map(LocalityResponse::from)
                .orElseThrow(() -> NotFoundException.of("Locality", slug));
    }

    public record SnapshotPage(List<ListingSnapshot> items, UUID next) {
    }
}
