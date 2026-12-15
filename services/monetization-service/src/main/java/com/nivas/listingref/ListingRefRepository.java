package com.nivas.listingref;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.nivas.contracts.listing.PropertyStatus;

public interface ListingRefRepository extends JpaRepository<ListingRef, UUID> {

    long countByOwnerIdAndStatus(UUID ownerId, PropertyStatus status);

    List<ListingRef> findByIdIn(Collection<UUID> ids);
}
