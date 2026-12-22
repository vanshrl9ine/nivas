package com.nivas.listingref;

import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.PropertyStatus;

/**
 * Reads and writes the listing replica.
 *
 * <p>Every read surface here (shortlist, comparison, recently viewed) goes
 * through {@link #cards}, so "what does a listing look like in this service" has
 * one answer, and "a listing we cannot show" is rendered the same way everywhere.
 * Drafts are in the replica (listing-service publishes a snapshot on create)
 * but are never shown.
 */
@Service
public class ListingReplica {

    private final ListingRefRepository repository;
    private final Clock clock;

    public ListingReplica(ListingRefRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * Applies a snapshot, newest version wins.
     *
     * @return what changed, so the caller can react to a listing going live
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Applied apply(ListingSnapshot snapshot) {
        repository.lock(lockKey(snapshot.id()));
        ListingRef ref = repository.findById(snapshot.id()).orElseGet(() -> new ListingRef(snapshot.id()));
        java.math.BigDecimal before = ref.getPrice();
        boolean changed = ref.apply(snapshot, clock.instant());
        // Not only when changed: learn() may already have stored this very version, and that is not the listing
        // going live, so this event is still the first news of it.
        boolean becameActive = snapshot.status() == PropertyStatus.ACTIVE && ref.isActive()
                && !ref.hasBeenSeenActive();
        if (becameActive) {
            ref.markSeenActive(clock.instant());
        }
        if (changed || becameActive) {
            repository.save(ref);
        }
        return new Applied(ref, changed, becameActive, before);
    }

    /**
     * Stores a listing read directly from listing-service because its events
     * have not arrived yet, so it renders at once. A listing already in the
     * replica is left alone: its events are on their way and also drive the
     * alerts, which a write here would pre-empt. For the same reason this never
     * counts as the listing going live.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void learn(ListingSnapshot snapshot) {
        repository.lock(lockKey(snapshot.id()));
        if (repository.existsById(snapshot.id())) {
            return;
        }
        ListingRef ref = new ListingRef(snapshot.id());
        ref.apply(snapshot, clock.instant());
        repository.save(ref);
    }

    /** One lock per listing. A collision only makes two listings' writes take turns. */
    private static long lockKey(UUID id) {
        return id.getMostSignificantBits() ^ id.getLeastSignificantBits();
    }

    /**
     * Cards in the order the ids were given, one per distinct id.
     *
     * <p>Order is the caller's ("most recently viewed first", "newest saved
     * first"), not the database's. A listing the replica has never seen still
     * gets a card, marked unavailable, rather than vanishing or failing the page.
     */
    @Transactional(readOnly = true)
    public List<ListingCard> cards(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, ListingRef> found = repository.findByIdIn(ids).stream()
                .collect(Collectors.toMap(ListingRef::getId, Function.identity()));
        Map<UUID, ListingCard> cards = new LinkedHashMap<>();
        for (UUID id : ids) {
            ListingRef ref = found.get(id);
            // An unpublished listing is rendered exactly like one never heard of.
            cards.putIfAbsent(id, ref == null || ref.isUnpublished()
                    ? ListingCard.unknown(id.toString()) : ListingCard.of(ref));
        }
        return List.copyOf(cards.values());
    }

    /**
     * Live listings in a locality, newest first, with the total.
     *
     * <p>Only the fallback for the locality page when search-service is down:
     * search is the authority on what is live, and the replica may lag it.
     */
    @Transactional(readOnly = true)
    public LocalityListings activeInLocality(UUID localityId, int limit) {
        List<ListingCard> cards = repository
                .findByLocalityIdAndStatusOrderByPublishedAtDesc(localityId, PropertyStatus.ACTIVE, Limit.of(limit))
                .stream().map(ListingCard::of).toList();
        return new LocalityListings(repository.countByLocalityIdAndStatus(localityId, PropertyStatus.ACTIVE), cards);
    }

    public record LocalityListings(long total, List<ListingCard> listings) {
    }

    @Transactional(readOnly = true)
    public boolean knows(UUID id) {
        return repository.existsById(id);
    }

    /** Known to the replica, and a draft or awaiting review. */
    @Transactional(readOnly = true)
    public boolean isUnpublished(UUID id) {
        return repository.findById(id).map(ListingRef::isUnpublished).orElse(false);
    }

    /**
     * @param changed       the snapshot was newer than the replica and was written
     * @param becameActive  this is the first time the replica has seen the listing
     *                      live — the trigger for instant alerts
     * @param previousPrice the replica's price before this snapshot (BE3-19); null for a new listing
     */
    public record Applied(ListingRef listing, boolean changed, boolean becameActive,
            java.math.BigDecimal previousPrice) {
    }
}
