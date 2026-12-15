package com.nivas.notification.inbox;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.nivas.notification.template.RenderedMessage;

/**
 * The per-user inbox. Every query takes the recipient id, so one user's items
 * cannot be reached through another's session even by a guessed item id.
 */
@Repository
public class InAppInbox {

    private final JdbcClient jdbc;

    public InAppInbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Item(UUID id, String template, String title, String body, String link, java.time.Instant createdAt,
            java.time.Instant readAt) {

        public boolean read() {
            return readAt != null;
        }
    }

    /** Idempotent per delivery: a retried attempt finds the row already there. */
    public void store(UUID deliveryId, UUID recipientId, String template, RenderedMessage message) {
        jdbc.sql("""
                INSERT INTO in_app_notifications (recipient_id, delivery_id, template, title, body, link)
                VALUES (:recipientId, :deliveryId, :template, :title, :body, :link)
                ON CONFLICT (delivery_id) DO NOTHING
                """)
                .param("recipientId", recipientId)
                .param("deliveryId", deliveryId)
                .param("template", template)
                .param("title", truncate(message.title(), 200))
                .param("body", message.body())
                .param("link", truncate(message.link(), 500))
                .update();
    }

    /** Unread first, newest first within each group. */
    public List<Item> page(UUID recipientId, int page, int size) {
        return jdbc.sql("""
                SELECT id, template, title, body, link, created_at, read_at FROM in_app_notifications
                WHERE recipient_id = :recipientId
                ORDER BY (read_at IS NULL) DESC, created_at DESC, id
                LIMIT :limit OFFSET :offset
                """)
                .param("recipientId", recipientId)
                .param("limit", size)
                .param("offset", (long) page * size)
                .query((rs, rowNum) -> {
                    Timestamp read = rs.getTimestamp("read_at");
                    return new Item(rs.getObject("id", UUID.class), rs.getString("template"),
                            rs.getString("title"), rs.getString("body"), rs.getString("link"),
                            rs.getTimestamp("created_at").toInstant(), read == null ? null : read.toInstant());
                })
                .list();
    }

    public long count(UUID recipientId) {
        return jdbc.sql("SELECT count(*) FROM in_app_notifications WHERE recipient_id = :recipientId")
                .param("recipientId", recipientId)
                .query(Long.class)
                .single();
    }

    public long unreadCount(UUID recipientId) {
        return jdbc.sql("""
                SELECT count(*) FROM in_app_notifications WHERE recipient_id = :recipientId AND read_at IS NULL
                """)
                .param("recipientId", recipientId)
                .query(Long.class)
                .single();
    }

    /**
     * @return empty if there is no such item for this recipient — whether it
     *         does not exist or belongs to someone else is not revealed
     */
    public Optional<Boolean> markRead(UUID recipientId, UUID itemId) {
        int updated = jdbc.sql("""
                UPDATE in_app_notifications SET read_at = coalesce(read_at, now())
                WHERE id = :id AND recipient_id = :recipientId
                """)
                .param("id", itemId)
                .param("recipientId", recipientId)
                .update();
        return updated == 1 ? Optional.of(true) : Optional.empty();
    }

    public int markAllRead(UUID recipientId) {
        return jdbc.sql("""
                UPDATE in_app_notifications SET read_at = now()
                WHERE recipient_id = :recipientId AND read_at IS NULL
                """)
                .param("recipientId", recipientId)
                .update();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
