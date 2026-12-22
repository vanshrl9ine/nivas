package com.nivas.listingref;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.contracts.listing.PropertyStatus;

public interface ListingRefRepository extends JpaRepository<ListingRef, UUID> {

    List<ListingRef> findByIdIn(Collection<UUID> ids);

    /** The locality page's fallback rail, backed by {@code ix_listing_ref_locality}. */
    List<ListingRef> findByLocalityIdAndStatusOrderByPublishedAtDesc(UUID localityId, PropertyStatus status,
            Limit limit);

    long countByLocalityIdAndStatus(UUID localityId, PropertyStatus status);

    /**
     * Holds the advisory lock {@code key} until the transaction ends. A row lock
     * cannot serialise two first writes of a listing: there is no row yet.
     */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(:key)) AS locked", nativeQuery = true)
    Integer lock(@Param("key") long key);
}
