package com.nivas.catalog.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One price change on one listing.
 *
 * <p>Append-only. Nothing mutates or deletes a row: the value of this table is
 * being able to say "this was ₹45,000 three weeks ago", which is exactly what a
 * mutable record cannot tell you.
 *
 * <p>Both sides of the change are stored rather than only the new price, so a
 * reader never has to join a row to its own predecessor to find out what
 * happened — and so the log stays readable if a row is ever backfilled out of
 * order.
 */
@Entity
@Table(name = "property_price_changes")
public class PropertyPriceChange {

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "property_id", nullable = false, updatable = false)
    private UUID propertyId;

    /** Null for the first entry — there was nothing before it. */
    @Column(name = "previous_price", updatable = false)
    private BigDecimal previousPrice;

    @Column(nullable = false, updatable = false)
    private BigDecimal price;

    @Column(name = "changed_at", nullable = false, updatable = false)
    private Instant changedAt;

    protected PropertyPriceChange() {
        // JPA
    }

    public PropertyPriceChange(UUID propertyId, BigDecimal previousPrice, BigDecimal price) {
        this.id = UUID.randomUUID();
        this.propertyId = propertyId;
        this.previousPrice = previousPrice;
        this.price = price;
        this.changedAt = Instant.now();
    }

    /** True when this change made the listing cheaper. */
    public boolean isReduction() {
        return previousPrice != null && price != null && price.compareTo(previousPrice) < 0;
    }

    /**
     * How far the price fell, as a positive percentage. Zero when it did not.
     *
     * <p>Rounded to one decimal because "down 8.3%" is a number a buyer can act
     * on and "down 8.33333%" is noise.
     */
    public BigDecimal reductionPercent() {
        if (!isReduction() || previousPrice.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return previousPrice.subtract(price)
                .multiply(BigDecimal.valueOf(100))
                .divide(previousPrice, 1, RoundingMode.HALF_UP);
    }

    public UUID getId() {
        return id;
    }

    public UUID getPropertyId() {
        return propertyId;
    }

    public BigDecimal getPreviousPrice() {
        return previousPrice;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public Instant getChangedAt() {
        return changedAt;
    }
}
