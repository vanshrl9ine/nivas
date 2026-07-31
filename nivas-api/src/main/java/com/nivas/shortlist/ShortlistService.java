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

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.search.PropertyLookup;
import com.nivas.search.dto.SearchDtos.PropertySummary;
import com.nivas.shortlist.domain.Shortlist;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonResponse;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonRow;
import com.nivas.shortlist.dto.ShortlistDtos.SavedListing;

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
    private final PropertyLookup lookup;

    public ShortlistService(ShortlistRepository repository, PropertyLookup lookup) {
        this.repository = repository;
        this.lookup = lookup;
    }

    /**
     * Saves a listing. Saving twice is the same save, not an error.
     *
     * <p>Idempotent by design: a double-tapped heart, or a retried request on a
     * flaky connection, must not produce two rows or a 409 the UI has to explain.
     */
    @Transactional
    public void save(UUID userId, UUID propertyId, String note) {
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
     * The saved list, newest first, hydrated from the index.
     *
     * <p>A saved listing that has since been taken down simply drops out rather
     * than rendering as a broken card — but the row stays, so if the seller
     * republishes it reappears where the buyer left it.
     */
    @Transactional(readOnly = true)
    public List<SavedListing> saved(UUID userId) {
        List<Shortlist> rows = repository.findByUserIdOrderByCreatedAtDesc(userId);
        if (rows.isEmpty()) {
            return List.of();
        }

        Map<UUID, Shortlist> byProperty = new LinkedHashMap<>();
        rows.forEach(row -> byProperty.put(row.getPropertyId(), row));

        return lookup.byIds(List.copyOf(byProperty.keySet())).stream()
                .map(summary -> {
                    Shortlist row = byProperty.get(UUID.fromString(summary.id()));
                    return new SavedListing(summary, row.getNote(), row.getCreatedAt());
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

        List<PropertySummary> listings = lookup.byIds(List.copyOf(unique));
        if (listings.size() < 2) {
            throw NotFoundException.of("Listings to compare", unique);
        }

        List<ComparisonRow> rows = new ArrayList<>();
        rows.add(row("Price", listings, s -> s.price() == null ? null : s.price().toPlainString()));
        rows.add(row("Price per sq.ft", listings,
                s -> s.pricePerSqft() == null ? null : s.pricePerSqft().toPlainString()));
        rows.add(row("Bedrooms", listings, s -> text(s.bedrooms())));
        rows.add(row("Bathrooms", listings, s -> text(s.bathrooms())));
        rows.add(row("Area (sq.ft)", listings, s -> text(s.areaSqft())));
        rows.add(row("Furnishing", listings, PropertySummary::furnishing));
        rows.add(row("Possession", listings, PropertySummary::possessionStatus));
        rows.add(row("Locality", listings, PropertySummary::localityName));
        rows.add(row("City", listings, PropertySummary::city));
        rows.add(row("Verified", listings, s -> text(s.verified())));
        rows.add(row("Photos", listings, s -> text(s.imageCount())));

        return new ComparisonResponse(listings, rows,
                rows.stream().filter(ComparisonRow::differs).count());
    }

    private static ComparisonRow row(String label, List<PropertySummary> listings,
            Function<PropertySummary, String> extract) {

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
