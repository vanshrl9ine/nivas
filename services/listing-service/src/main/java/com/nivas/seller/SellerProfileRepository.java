package com.nivas.seller;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SellerProfileRepository extends JpaRepository<SellerProfile, UUID> {

    /** Asks the database, whatever the transaction has loaded: see {@link ListingQuota#requireEnabled}. */
    boolean existsByUserIdAndEnabledFalse(UUID userId);
}
