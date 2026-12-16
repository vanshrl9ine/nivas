package com.nivas.notification.inbox;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.annotation.JsonInclude;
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
            java.time.Instant readAt, @JsonInclude(JsonInclude.Include.NON_NULL) Promotion promotion) {

        public Item(UUID id, String template, String title, String body, String link, java.time.Instant createdAt,
                java.time.Instant readAt) {
            this(id, template, title, body, link, createdAt, readAt, null);
        }

        public boolean read() {
            return readAt != null;
        }
    }

    /**
     * §3.16: the sponsored home of an alert's in-app item (BE3-11). The web
     * reports its impression with {@code impressionToken} (the alert's
     * {@code inAppToken}) through analytics' beacon, so nothing is counted here.
     */
    public record Promotion(String surface, String creativeSlot, String impressionToken, PromotedListing listing) {
    }

    /** The listing fields of §3.16, as engagement-service put them in the alert. */
    public record PromotedListing(String id, String ref, String slug, String title, BigDecimal price,
            Short bedrooms, String localityName, String city, String coverImageUrl) {
    }

    /** One creative slot for the in-app copy of the alert sponsor (tech-design §A4.2). */
    static final String IN_APP_SLOT = "alert_inapp_1";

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
                SELECT n.id, n.template, n.title, n.body, n.link, n.created_at, n.read_at,
                       d.params ->> 'promotion.surface'        AS p_surface,
                       d.params ->> 'promotion.inAppToken'     AS p_token,
                       d.params ->> 'promotion.listingId'      AS p_listing,
                       d.params ->> 'promotion.ref'            AS p_ref,
                       d.params ->> 'promotion.slug'           AS p_slug,
                       d.params ->> 'promotion.title'          AS p_title,
                       d.params ->> 'promotion.price'          AS p_price,
                       d.params ->> 'promotion.bedrooms'       AS p_bedrooms,
                       d.params ->> 'promotion.localityName'   AS p_locality,
                       d.params ->> 'promotion.city'           AS p_city,
                       d.params ->> 'promotion.coverImageUrl'  AS p_cover
                FROM in_app_notifications n
                LEFT JOIN notification_deliveries d ON d.id = n.delivery_id
                WHERE n.recipient_id = :recipientId
                ORDER BY (n.read_at IS NULL) DESC, n.created_at DESC, n.id
                LIMIT :limit OFFSET :offset
                """)
                .param("recipientId", recipientId)
                .param("limit", size)
                .param("offset", (long) page * size)
                .query((rs, rowNum) -> {
                    Timestamp read = rs.getTimestamp("read_at");
                    return new Item(rs.getObject("id", UUID.class), rs.getString("template"),
                            rs.getString("title"), rs.getString("body"), rs.getString("link"),
                            rs.getTimestamp("created_at").toInstant(), read == null ? null : read.toInstant(),
                            promotion(rs));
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

    /** Only a complete sponsor: a token and a listing id, else the item simply has none. */
    private static Promotion promotion(ResultSet rs) throws SQLException {
        String token = rs.getString("p_token");
        String listingId = rs.getString("p_listing");
        if (token == null || token.isBlank() || listingId == null || listingId.isBlank()) {
            return null;
        }
        String surface = rs.getString("p_surface");
        return new Promotion(surface == null ? "ALERT_EMAIL" : surface, IN_APP_SLOT, token,
                new PromotedListing(listingId, rs.getString("p_ref"), rs.getString("p_slug"), rs.getString("p_title"),
                        decimal(rs.getString("p_price")), shortValue(rs.getString("p_bedrooms")),
                        rs.getString("p_locality"), rs.getString("p_city"), rs.getString("p_cover")));
    }

    private static BigDecimal decimal(String value) {
        try {
            return value == null ? null : new BigDecimal(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Short shortValue(String value) {
        try {
            return value == null ? null : Short.valueOf(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
