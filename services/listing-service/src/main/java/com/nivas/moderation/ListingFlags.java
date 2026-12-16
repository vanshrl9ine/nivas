package com.nivas.moderation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code listing_flags}: why a listing sits in the NEW_SELLERS or AUTO_FLAGGED queue (BE1-15). */
@Repository
public class ListingFlags {

    public static final String NEW_SELLER = "NEW_SELLER";

    private final JdbcTemplate jdbc;

    public ListingFlags(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A seller's first published listing: it stays live and a moderator looks at it. */
    public void newSeller(UUID propertyId, Instant at) {
        jdbc.update("""
                INSERT INTO listing_flags (property_id, code, detail, created_at)
                VALUES (?, 'NEW_SELLER', 'First listing from this seller', ?)
                ON CONFLICT DO NOTHING
                """, propertyId, Timestamp.from(at));
    }

    /** For the automated publish checks (BE1-18). */
    public void raise(UUID propertyId, String code, String detail, Instant at) {
        jdbc.update("INSERT INTO listing_flags (property_id, code, detail, created_at) VALUES (?, ?, ?, ?)",
                propertyId, code, detail, Timestamp.from(at));
    }

    /** Raises {@code code} unless the listing already has it open (BE1-18). */
    public void raiseOnce(UUID propertyId, String code, String detail, Instant at) {
        jdbc.update("""
                INSERT INTO listing_flags (property_id, code, detail, created_at)
                SELECT ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM listing_flags
                                  WHERE property_id = ? AND code = ? AND resolved_at IS NULL)
                """, propertyId, code, detail == null || detail.length() <= 240 ? detail : detail.substring(0, 240),
                Timestamp.from(at), propertyId, code);
    }

    public void acknowledge(UUID propertyId, Instant at) {
        jdbc.update("UPDATE listing_flags SET acknowledged_at = ? WHERE property_id = ? AND resolved_at IS NULL "
                + "AND acknowledged_at IS NULL", Timestamp.from(at), propertyId);
    }

    public void resolve(UUID propertyId, Instant at) {
        jdbc.update("UPDATE listing_flags SET resolved_at = ? WHERE property_id = ? AND resolved_at IS NULL",
                Timestamp.from(at), propertyId);
    }
}
