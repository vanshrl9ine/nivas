package com.nivas.media;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code media_uploads} in plain SQL. */
@Repository
public class MediaUploads {

    private static final String COLUMNS = "id, owner_id, status, reason, content_type, size_bytes, width, height, "
            + "attached_property_id, created_at";

    private final JdbcTemplate jdbc;

    public MediaUploads(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public UUID insert(UUID ownerId, String contentType, long sizeBytes, Instant at) {
        return jdbc.queryForObject("""
                INSERT INTO media_uploads (owner_id, content_type, size_bytes, created_at)
                VALUES (?, ?, ?, ?) RETURNING id
                """, UUID.class, ownerId, contentType, sizeBytes, Timestamp.from(at));
    }

    public Optional<MediaUpload> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM media_uploads WHERE id = ?", (rs, row) -> upload(rs), id)
                .stream().findFirst();
    }

    /** The rows, locked until the transaction ends, so two listings cannot claim one photo at once. */
    public List<MediaUpload> lockAll(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM media_uploads WHERE id = ANY (?) ORDER BY id FOR UPDATE",
                (rs, row) -> upload(rs), (Object) ids.toArray(UUID[]::new));
    }

    /** Uploads of this owner not on any listing and not yet cleaned up. */
    public long unattached(UUID ownerId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM media_uploads
                WHERE owner_id = ? AND attached_property_id IS NULL AND status <> 'DELETED'
                """, Long.class, ownerId);
    }

    /** PENDING → QUEUED; false if it was not PENDING. */
    public boolean queue(UUID id, Instant at) {
        return jdbc.update("UPDATE media_uploads SET status = 'QUEUED', completed_at = ? WHERE id = ? "
                + "AND status = 'PENDING'", Timestamp.from(at), id) == 1;
    }

    /**
     * Claims up to {@code limit} queued uploads for this worker. Rows another
     * instance holds are skipped; a claim older than {@code stale} (a crashed
     * worker) is taken over.
     */
    public List<MediaUpload> claim(int limit, Instant now, Instant stale) {
        return jdbc.query("""
                UPDATE media_uploads SET status = 'PROCESSING', claimed_at = ?, attempts = attempts + 1
                WHERE id IN (SELECT id FROM media_uploads
                             WHERE status = 'QUEUED' OR (status = 'PROCESSING' AND claimed_at < ?)
                             ORDER BY completed_at, id
                             LIMIT ?
                             FOR UPDATE SKIP LOCKED)
                RETURNING
                """ + COLUMNS + ", attempts", (rs, row) -> upload(rs), Timestamp.from(now), Timestamp.from(stale),
                limit);
    }

    public int attempts(UUID id) {
        return jdbc.queryForObject("SELECT attempts FROM media_uploads WHERE id = ?", Integer.class, id);
    }

    public void ready(UUID id, int width, int height, long dhash, Instant at) {
        jdbc.update("UPDATE media_uploads SET status = 'READY', reason = NULL, width = ?, height = ?, dhash = ?, "
                + "processed_at = ? WHERE id = ? AND status = 'PROCESSING'", width, height, dhash,
                Timestamp.from(at), id);
    }

    public void reject(UUID id, String reason, Instant at) {
        jdbc.update("UPDATE media_uploads SET status = 'REJECTED', reason = ?, processed_at = ? "
                + "WHERE id = ? AND status = 'PROCESSING'", reason, Timestamp.from(at), id);
    }

    /** Marks these uploads as shown by the listing, and the listing's others as taken off it. */
    public void attach(UUID propertyId, Collection<UUID> ids, Instant at) {
        UUID[] keep = ids.toArray(UUID[]::new);
        jdbc.update("""
                UPDATE media_uploads SET attached_property_id = NULL, detached_at = ?
                WHERE attached_property_id = ? AND NOT (id = ANY (?))
                """, Timestamp.from(at), propertyId, keep);
        if (keep.length > 0) {
            jdbc.update("UPDATE media_uploads SET attached_property_id = ?, detached_at = NULL WHERE id = ANY (?)",
                    propertyId, keep);
        }
    }

    /**
     * Takes every upload off a listing that is taken down (review B1-W2-6); each
     * starts its detached clock at {@code at}.
     *
     * @return the uploads taken off
     */
    public List<UUID> detachAll(UUID propertyId, Instant at) {
        return jdbc.queryForList("""
                UPDATE media_uploads SET attached_property_id = NULL, detached_at = ?
                WHERE attached_property_id = ? RETURNING id
                """, UUID.class, Timestamp.from(at), propertyId);
    }

    /** Which of these uploads are already deleted. */
    public java.util.Set<UUID> deleted(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT id FROM media_uploads WHERE id = ANY (?) AND status = 'DELETED'", UUID.class,
                (Object) ids.toArray(UUID[]::new)));
    }

    /**
     * Uploads to clean up: never attached and older than {@code orphanBefore},
     * or taken off a listing before {@code detachedBefore}.
     */
    public List<MediaUpload> expired(Instant orphanBefore, Instant detachedBefore, int limit) {
        return jdbc.query("SELECT " + COLUMNS + """
                 FROM media_uploads
                WHERE attached_property_id IS NULL AND status <> 'DELETED'
                  AND ((detached_at IS NULL AND created_at < ?) OR detached_at < ?)
                ORDER BY created_at
                LIMIT ?
                """, (rs, row) -> upload(rs), Timestamp.from(orphanBefore), Timestamp.from(detachedBefore), limit);
    }

    /** Marks a cleaned-up upload; false if it was attached in the meantime. */
    public boolean markDeleted(UUID id, Instant at) {
        return jdbc.update("UPDATE media_uploads SET status = 'DELETED', deleted_at = ? "
                + "WHERE id = ? AND attached_property_id IS NULL AND status <> 'DELETED'", Timestamp.from(at),
                id) == 1;
    }

    private static MediaUpload upload(ResultSet rs) throws SQLException {
        return new MediaUpload(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getString("status"), rs.getString("reason"), rs.getString("content_type"),
                rs.getLong("size_bytes"), (Integer) rs.getObject("width"), (Integer) rs.getObject("height"),
                rs.getObject("attached_property_id", UUID.class), rs.getTimestamp("created_at").toInstant());
    }
}
