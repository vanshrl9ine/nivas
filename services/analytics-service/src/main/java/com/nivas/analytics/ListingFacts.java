package com.nivas.analytics;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.nivas.contracts.listing.PropertyStatus;

/** Reads {@code listing_facts}. Writes happen only in the event listeners. */
@Repository
public class ListingFacts {

    private final JdbcClient jdbc;

    public ListingFacts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ListingFact> find(UUID listingId) {
        return jdbc.sql("SELECT * FROM listing_facts WHERE listing_id = :id")
                .param("id", listingId)
                .query((rs, rowNum) -> map(rs))
                .optional();
    }

    public long countByOwnerAndStatus(UUID ownerId, PropertyStatus status) {
        return jdbc.sql("SELECT count(*) FROM listing_facts WHERE owner_id = :ownerId AND status = :status")
                .param("ownerId", ownerId)
                .param("status", status.name())
                .query(Long.class)
                .single();
    }

    static ListingFact map(ResultSet rs) throws SQLException {
        Timestamp published = rs.getTimestamp("published_at");
        Object bedrooms = rs.getObject("bedrooms");
        Object area = rs.getObject("area_sqft");
        return new ListingFact(
                rs.getObject("listing_id", UUID.class),
                rs.getObject("owner_id", UUID.class),
                PropertyStatus.valueOf(rs.getString("status")),
                rs.getString("title"),
                rs.getString("listing_type"),
                rs.getString("property_type"),
                bedrooms == null ? null : ((Number) bedrooms).shortValue(),
                rs.getString("city"),
                rs.getObject("locality_id", UUID.class),
                area == null ? null : ((Number) area).intValue(),
                rs.getBigDecimal("price"),
                rs.getBigDecimal("price_per_sqft"),
                rs.getBoolean("verified"),
                rs.getLong("view_count"),
                published == null ? null : published.toInstant(),
                rs.getLong("version"));
    }
}
