package com.nivas.moderation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code listing_reports} in plain SQL. */
@Repository
public class ListingReports {

    private final JdbcTemplate jdbc;

    public ListingReports(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serialises reports on one listing until the transaction ends, so the
     * duplicate check and the auto-hide count never race each other.
     */
    public void lockListing(UUID listingId) {
        jdbc.queryForObject("SELECT 1 FROM (SELECT pg_advisory_xact_lock(?, hashtext(?))) AS locked",
                Integer.class, 0x5245504f /* "REPO" */, listingId.toString());
    }

    public boolean reportedSince(UUID listingId, UUID userId, UUID reporterKey, Instant since) {
        if (userId == null && reporterKey == null) {
            return false;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM listing_reports
                               WHERE property_id = ? AND created_at > ?
                                 AND (reporter_user_id = ? OR reporter_key = ?))
                """, Boolean.class, listingId, Timestamp.from(since), userId, reporterKey));
    }

    public UUID insert(UUID listingId, ReportReason reason, String details, UUID userId, UUID reporterKey,
            boolean phoneVerified, Instant at) {
        return jdbc.queryForObject("""
                INSERT INTO listing_reports (property_id, reason, details, reporter_user_id, reporter_key,
                                             reporter_phone_verified, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, UUID.class, listingId, reason.name(), details, userId, reporterKey, phoneVerified,
                Timestamp.from(at));
    }

    /**
     * Distinct signed-in reporters with a verified phone whose report on the
     * listing is still open and newer than {@code since}, the owner excluded.
     */
    public long verifiedReporters(UUID listingId, UUID ownerId, Instant since) {
        return jdbc.queryForObject("""
                SELECT count(DISTINCT reporter_user_id) FROM listing_reports
                WHERE property_id = ? AND status = 'OPEN' AND created_at > ?
                  AND reporter_phone_verified AND reporter_user_id <> ?
                """, Long.class, listingId, Timestamp.from(since), ownerId);
    }

    public List<ListingReport> page(ReportStatus status, int offset, int size) {
        return jdbc.query("""
                SELECT id, property_id, reason, status, created_at, details FROM listing_reports
                WHERE (CAST(? AS varchar) IS NULL OR status = ?)
                ORDER BY created_at, id
                OFFSET ? LIMIT ?
                """, (rs, row) -> report(rs), name(status), name(status), offset, size);
    }

    public long count(ReportStatus status) {
        return jdbc.queryForObject("SELECT count(*) FROM listing_reports WHERE (CAST(? AS varchar) IS NULL OR status = ?)",
                Long.class, name(status), name(status));
    }

    /** Marks the listing's open reports as seen by a moderator (stops the overdue clock). */
    public void acknowledge(UUID listingId, Instant at) {
        jdbc.update("UPDATE listing_reports SET acknowledged_at = ? WHERE property_id = ? AND status = 'OPEN' "
                + "AND acknowledged_at IS NULL", Timestamp.from(at), listingId);
    }

    /**
     * Closes the listing's open reports with a decision.
     *
     * @return the signed-in reporters among them, each once, to tell the outcome
     */
    public List<UUID> resolve(UUID listingId, ReportStatus outcome, Instant at) {
        return jdbc.queryForList("""
                WITH closed AS (
                    UPDATE listing_reports SET status = ?, resolved_at = ?
                    WHERE property_id = ? AND status = 'OPEN'
                    RETURNING reporter_user_id)
                SELECT DISTINCT reporter_user_id FROM closed WHERE reporter_user_id IS NOT NULL
                """, UUID.class, outcome.name(), Timestamp.from(at), listingId);
    }

    private static String name(ReportStatus status) {
        return status == null ? null : status.name();
    }

    private static ListingReport report(ResultSet rs) throws SQLException {
        return new ListingReport(rs.getObject("id", UUID.class), rs.getObject("property_id", UUID.class),
                ReportReason.valueOf(rs.getString("reason")), ReportStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("created_at").toInstant(), rs.getString("details"));
    }
}
