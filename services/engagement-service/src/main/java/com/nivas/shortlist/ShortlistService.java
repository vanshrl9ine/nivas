package com.nivas.shortlist;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.listingref.ListingCard;
import com.nivas.listingref.ListingClient;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingReplica;
import com.nivas.shortlist.domain.Shortlist;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonResponse;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonRow;
import com.nivas.shortlist.dto.ShortlistDtos.SavedListing;
import com.nivas.users.DeletedUsers;

/**
 * A buyer's own list, and the comparison built from it.
 */
@Service
public class ShortlistService {

    /**
     * Comparing more than this stops being a table and starts being a
     * spreadsheet nobody reads. Also bounds the lookup.
     */
    private static final int MAX_COMPARE = 4;

    private final ShortlistRepository repository;
    private final ListingReplica replica;
    private final ListingClient listingClient;
    private final DeletedUsers deletedUsers;
    private final TransactionTemplate tx;

    public ShortlistService(ShortlistRepository repository, ListingReplica replica, ListingClient listingClient,
            DeletedUsers deletedUsers, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.replica = replica;
        this.listingClient = listingClient;
        this.deletedUsers = deletedUsers;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * Saves a listing. Saving twice is the same save, not an error.
     *
     * <p>Idempotent by design: a double-tapped heart, or a retried request on a
     * flaky connection, must not produce two rows or a 409 the UI has to explain.
     *
     * <p>The monolith's foreign key refused an id that was not a listing. Here the
     * replica answers that. It trails listing-service by about a second, so when
     * it has never heard of the id, or still has the listing as a draft,
     * listing-service is asked once: the listing may have been published a moment
     * ago. If listing-service cannot be reached, an unknown id is accepted
     * anyway: refusing a buyer's heart because a dependency is having a bad
     * minute is the wrong way round, and a bogus id merely renders as
     * unavailable. A known draft stays a 404.
     */
    public void save(UUID userId, UUID propertyId, String note) {
        boolean known = replica.knows(propertyId);
        if (!known || replica.isUnpublished(propertyId)) {
            ListingClient.Lookup lookup = listingClient.snapshot(propertyId);
            boolean published = lookup.snapshot().filter(s -> !ListingRef.isUnpublished(s.status())).isPresent();
            if (!published && (known || lookup.answered())) {
                // Same answer as listing-service gives for a draft: it does not exist yet.
                throw NotFoundException.of("Listing", propertyId);
            }
            lookup.snapshot().ifPresent(snapshot -> tx.executeWithoutResult(status -> replica.learn(snapshot)));
        }
        try {
            tx.executeWithoutResult(status -> upsert(userId, propertyId, note));
        } catch (DataIntegrityViolationException e) {
            // A double tap: the other request saved it between our read and our insert. This time it is found.
            tx.executeWithoutResult(status -> upsert(userId, propertyId, note));
        }
    }

    private void upsert(UUID userId, UUID propertyId, String note) {
        deletedUsers.refuse(userId);
        repository.findByUserIdAndPropertyId(userId, propertyId)
                .ifPresentOrElse(
                        existing -> {
                            // A second save with a note is an edit, not a no-op.
                            if (note != null && !note.isBlank()) {
                                existing.editNote(note);
                            }
                        },
                        () -> repository.save(new Shortlist(userId, propertyId, note)));
    }

    @Transactional
    public void remove(UUID userId, UUID propertyId) {
        repository.deleteByUserIdAndPropertyId(userId, propertyId);
    }

    @Transactional(readOnly = true)
    public boolean isSaved(UUID userId, UUID propertyId) {
        return repository.existsByUserIdAndPropertyId(userId, propertyId);
    }

    /**
     * The saved list, newest first, rendered from the listing replica.
     *
     * <p>A saved listing that has since been taken down stays on the list,
     * marked unavailable, rather than vanishing (the monolith dropped it). A
     * buyer who finds a saved home missing assumes the app lost it; "rented out"
     * is an answer. The row stays either way, so if the seller republishes it
     * is live again where the buyer left it.
     */
    @Transactional(readOnly = true)
    public List<SavedListing> saved(UUID userId) {
        List<Shortlist> rows = repository.findByUserIdOrderByCreatedAtDesc(userId);
        if (rows.isEmpty()) {
            return List.of();
        }

        Map<UUID, Shortlist> byProperty = new LinkedHashMap<>();
        rows.forEach(row -> byProperty.put(row.getPropertyId(), row));

        return replica.cards(byProperty.keySet()).stream()
                .map(card -> {
                    Shortlist row = byProperty.get(UUID.fromString(card.id()));
                    return new SavedListing(card, row.getNote(), row.getCreatedAt());
                })
                .toList();
    }

    /**
     * Side-by-side comparison, with the rows that actually differ marked.
     *
     * <p>The marking is the whole feature. A comparison table where every row
     * looks alike is just three cards in a trench coat — what a buyer is trying
     * to find is the handful of attributes on which the choice actually turns,
     * and that is a property of the <em>set</em>, not of any one listing. So the
     * server computes it once rather than leaving each client to re-derive it.
     */
    @Transactional(readOnly = true)
    public ComparisonResponse compare(List<UUID> propertyIds) {
        if (propertyIds == null || propertyIds.size() < 2) {
            throw new BadRequestException("Pick at least two listings to compare");
        }
        Set<UUID> unique = new LinkedHashSet<>(propertyIds);
        if (unique.size() > MAX_COMPARE) {
            throw new BadRequestException(
                    "Compare up to %d listings at a time".formatted(MAX_COMPARE));
        }

        // A listing that has gone off the market is still compared, flagged as
        // unavailable — the buyer may be comparing against the one that got away.
        // Ids this service has never heard of, and drafts, are dropped.
        List<ListingCard> listings = replica.cards(unique).stream()
                .filter(card -> card.status() != null)
                .toList();
        if (listings.size() < 2) {
            throw NotFoundException.of("Listings to compare", unique);
        }

        List<ComparisonRow> rows = new ArrayList<>();
        rows.add(row("Availability", listings, s -> s.available() ? "Available" : "No longer available"));
        rows.add(row("Price", listings, s -> s.price() == null ? null : s.price().toPlainString()));
        rows.add(row("Price per sq.ft", listings,
                s -> s.pricePerSqft() == null ? null : s.pricePerSqft().toPlainString()));
        rows.add(row("Bedrooms", listings, s -> text(s.bedrooms())));
        rows.add(row("Bathrooms", listings, s -> text(s.bathrooms())));
        rows.add(row("Area (sq.ft)", listings, s -> text(s.areaSqft())));
        rows.add(row("Furnishing", listings, ListingCard::furnishing));
        rows.add(row("Possession", listings, ListingCard::possessionStatus));
        rows.add(row("Locality", listings, ListingCard::localityName));
        rows.add(row("City", listings, ListingCard::city));
        // No "Verified" row: DEC-05 allows no verified claim on a listing (DEC-112 b).
        rows.add(row("Photos", listings, s -> text(s.imageCount())));

        return new ComparisonResponse(listings, rows,
                rows.stream().filter(ComparisonRow::differs).count());
    }

    private static ComparisonRow row(String label, List<ListingCard> listings,
            Function<ListingCard, String> extract) {

        List<String> values = listings.stream().map(extract).toList();

        /*
         * Nulls count as a value. Two listings where one states its furnishing
         * and the other does not have genuinely told the buyer different things,
         * and folding that into "same" would hide a real gap in the data.
         */
        boolean differs = values.stream().distinct().count() > 1;

        return new ComparisonRow(label, values, differs);
    }

    private static String text(Object value) {
        return Objects.toString(value, null);
    }
}
