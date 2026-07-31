package com.nivas.catalog;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.catalog.domain.PropertyPriceChange;

public interface PropertyPriceChangeRepository extends JpaRepository<PropertyPriceChange, UUID> {

    List<PropertyPriceChange> findByPropertyIdOrderByChangedAtDesc(UUID propertyId, Limit limit);

    /**
     * The highest price this listing has carried since a cut-off.
     *
     * <p>Drives the "reduced" badge. Deliberately the peak rather than the
     * immediately previous price: a seller who drops from 50k to 45k and then
     * nudges to 46k has still come down 8% from where they started, and that is
     * the number a buyer cares about. Comparing only against the last change
     * would report a 2% *rise* and hide a real reduction.
     */
    @Query("""
            SELECT max(c.price) FROM PropertyPriceChange c
            WHERE c.propertyId = :propertyId AND c.changedAt >= :since
            """)
    Optional<BigDecimal> peakPriceSince(@Param("propertyId") UUID propertyId,
            @Param("since") Instant since);
}
