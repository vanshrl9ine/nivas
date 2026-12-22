package com.nivas.catalog;

import com.nivas.contracts.listing.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.catalog.domain.Property;
import com.nivas.contracts.listing.PropertyStatus;

public interface PropertyRepository extends JpaRepository<Property, UUID> {

    /**
     * Loads a listing with everything the detail page and the indexer need.
     *
     * <p>Only the to-one associations are in the graph. Adding {@code images} and
     * {@code amenities} as well seems like an obvious win — one round trip
     * instead of three — and silently returns a Cartesian product: joining two
     * collections in one query yields |images| × |amenities| rows, and Hibernate
     * hands back that many duplicated elements. A listing with 4 photos and 4
     * amenities returned 16 images, each repeated four times.
     *
     * <p>That was not merely cosmetic. It multiplied every detail payload, and
     * the indexer derives {@code imageCount} from the same list, so the "has 3+
     * photos" relevance boost was scoring against a fabricated number.
     *
     * <p>The collections are instead {@code @BatchSize}-annotated on the entity,
     * so they load in a couple of extra queries rather than N+1 — and correctly.
     */
    @EntityGraph(attributePaths = { "locality" })
    @Query("SELECT p FROM Property p WHERE p.id = :id")
    Optional<Property> findByIdWithDetail(@Param("id") UUID id);

    /** The few columns a view beacon needs, without loading the aggregate. */
    interface ViewTargetRow {
        UUID getOwnerId();

        String getCity();

        PropertyStatus getStatus();
    }

    Optional<ViewTargetRow> findViewTargetById(UUID id);

    @EntityGraph(attributePaths = { "locality" })
    @Query("SELECT p FROM Property p WHERE p.publicRef = :ref")
    Optional<Property> findByPublicRef(@Param("ref") String ref);

    @EntityGraph(attributePaths = { "locality", "images" })
    Page<Property> findByOwnerId(UUID ownerId, Pageable pageable);

    @EntityGraph(attributePaths = { "locality", "images" })
    Page<Property> findByOwnerIdAndStatus(UUID ownerId, PropertyStatus status, Pageable pageable);

    /** The seller's listings in these states, locked: a deactivated seller's are archived (B1-W2-3). */
    @Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Property p WHERE p.ownerId = :ownerId AND p.status IN :statuses ORDER BY p.id")
    List<Property> lockByOwnerIdAndStatusIn(@Param("ownerId") UUID ownerId,
            @Param("statuses") java.util.Collection<PropertyStatus> statuses);

    Optional<Property> findByIdAndOwnerId(UUID id, UUID ownerId);

    /** Whether the seller ever had a listing go live (first listings go to the NEW_SELLERS queue). */
    boolean existsByOwnerIdAndPublishedAtIsNotNull(UUID ownerId);

    /**
     * Relative increment, so concurrent flushes compose instead of clobbering.
     *
     * <p>Deliberately does not touch {@code updated_at} or {@code version}: a view
     * is not an edit, and bumping the version would both invalidate other writers'
     * optimistic locks and trigger a pointless reindex.
     */
    boolean existsByPublicRef(String publicRef);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "UPDATE properties SET view_count = view_count + :delta WHERE id = :id", nativeQuery = true)
    int incrementViewCount(@Param("id") UUID id, @Param("delta") long delta);

    /**
     * Keyset pagination over the searchable set for a full index rebuild.
     *
     * <p>Ordered by id and resumed with {@code id > :after} rather than an
     * offset: an offset walk over a table that is being written to skips or
     * repeats rows as listings come and go, and gets slower page by page.
     */
    @Query("SELECT p.id FROM Property p WHERE p.status = :status AND p.id > :after ORDER BY p.id")
    List<UUID> findIdsByStatusAfter(@Param("status") PropertyStatus status, @Param("after") UUID after,
            Pageable pageable);

    /** Same walk over every status, for consumers (analytics) that want drafts and closed listings too. */
    @Query("SELECT p.id FROM Property p WHERE p.id > :after ORDER BY p.id")
    List<UUID> findIdsAfter(@Param("after") UUID after, Pageable pageable);

    /** Live listings whose paid or free listing period has run out. */
    @Query("SELECT p.id FROM Property p WHERE p.status = com.nivas.contracts.listing.PropertyStatus.ACTIVE "
            + "AND p.expiresAt IS NOT NULL AND p.expiresAt < :now")
    List<UUID> findExpiredIds(@Param("now") java.time.Instant now, Pageable pageable);

    long countByStatus(PropertyStatus status);

    long countByOwnerId(UUID ownerId);

    /** Drives the plan quota: what is live now, not what was ever created. */
    long countByOwnerIdAndStatus(UUID ownerId, PropertyStatus status);

    /** Live listings that reports have hidden for now (DEC-15). */
    long countByOwnerIdAndStatusAndHeldForReviewAtIsNotNull(UUID ownerId, PropertyStatus status);

    /** Same reasoning as {@link #findByIdWithDetail}: to-one only, collections batched. */
    @EntityGraph(attributePaths = { "locality" })
    List<Property> findByIdIn(List<UUID> ids);
}
