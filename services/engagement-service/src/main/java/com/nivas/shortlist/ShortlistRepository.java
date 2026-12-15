package com.nivas.shortlist;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.nivas.shortlist.domain.Shortlist;

public interface ShortlistRepository extends JpaRepository<Shortlist, UUID> {

    List<Shortlist> findByUserIdOrderByCreatedAtDesc(UUID userId);

    Optional<Shortlist> findByUserIdAndPropertyId(UUID userId, UUID propertyId);

    void deleteByUserIdAndPropertyId(UUID userId, UUID propertyId);

    /** Powers the filled-heart state without fetching every saved row. */
    boolean existsByUserIdAndPropertyId(UUID userId, UUID propertyId);

    long countByUserId(UUID userId);
}
