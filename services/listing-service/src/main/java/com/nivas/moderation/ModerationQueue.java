package com.nivas.moderation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.nivas.contracts.listing.SellerType;
import com.nivas.seller.SellerSummary;

/**
 * The three moderation queues (§3.13, BE1-15), read in plain SQL.
 *
 * <ul>
 *   <li>REPORTS: listings with open reports, most reported first (anonymous
 *       reports count here, DEC-15), then oldest first;</li>
 *   <li>NEW_SELLERS: first listings of new sellers nobody has looked at yet;</li>
 *   <li>AUTO_FLAGGED: listings an automated check flagged (BE1-18), not yet
 *       looked at.</li>
 * </ul>
 */
@Repository
public class ModerationQueue {

    public enum Type {
        REPORTS, NEW_SELLERS, AUTO_FLAGGED
    }

    public record Listing(UUID id, String ref, String title, String status, String city) {
    }

    public record ReasonCount(String reason, long count) {
    }

    public record Flag(String code, String detail) {
    }

    public record DueBy(Instant ack24h, Instant resolve15d) {
    }

    /**
     * Who listed it, for the seller actions in the console. {@code joinedAt}
     * (account creation) is not replicated to listing-service and is null
     * until it is; {@code firstListedAt} is when their first listing went live.
     */
    public record Seller(UUID userId, String displayName, String sellerType, Instant joinedAt,
            Instant firstListedAt) {
    }

    public record Item(Listing listing, Seller seller, long openReports, List<ReasonCount> reasons, Instant oldestReportAt,
            Instant acknowledgedAt, boolean overdue, List<Flag> flags, DueBy dueBy) {
    }

    static final Duration RESOLVE_WITHIN = Duration.ofDays(15);

    private static final String REPORT_STATS = """
            LEFT JOIN LATERAL (
                SELECT count(*) AS open_reports, min(r.created_at) AS oldest_report,
                       CASE WHEN count(*) > 0 AND bool_and(r.acknowledged_at IS NOT NULL)
                            THEN max(r.acknowledged_at) END AS acknowledged_at,
                       bool_or(r.acknowledged_at IS NULL AND r.created_at < ?) AS report_overdue
                FROM listing_reports r WHERE r.property_id = p.id AND r.status = 'OPEN') rs ON true
            LEFT JOIN LATERAL (
                SELECT min(f.created_at) AS oldest_flag,
                       bool_or(f.acknowledged_at IS NULL AND f.created_at < ?) AS flag_overdue
                FROM listing_flags f WHERE f.property_id = p.id AND f.resolved_at IS NULL) fs ON true
            """;

    private final JdbcTemplate jdbc;

    public ModerationQueue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long count(Type type) {
        return jdbc.queryForObject("SELECT count(*) FROM properties p WHERE " + membership(type), Long.class);
    }

    public List<Item> page(Type type, int offset, int size, Instant now, Duration ackSla) {
        Timestamp overdueBefore = Timestamp.from(now.minus(ackSla));
        String order = type == Type.REPORTS ? "rs.open_reports DESC, rs.oldest_report, p.id"
                : "fs.oldest_flag, p.id";
        List<Row> rows = jdbc.query("""
                SELECT p.id, p.owner_id, p.public_ref, p.title, p.status, p.city, rs.open_reports, rs.oldest_report,
                       rs.acknowledged_at, rs.report_overdue, fs.oldest_flag, fs.flag_overdue
                FROM properties p
                """ + REPORT_STATS + " WHERE " + membership(type) + " ORDER BY " + order + " OFFSET ? LIMIT ?",
                (rs, n) -> row(rs), overdueBefore, overdueBefore, offset, size);
        if (rows.isEmpty()) {
            return List.of();
        }
        UUID[] ids = rows.stream().map(Row::id).toArray(UUID[]::new);
        Map<UUID, List<ReasonCount>> reasons = new HashMap<>();
        jdbc.query("""
                SELECT property_id, reason, count(*) AS n FROM listing_reports
                WHERE status = 'OPEN' AND property_id = ANY (?)
                GROUP BY property_id, reason ORDER BY property_id, count(*) DESC, reason
                """, rs -> {
            reasons.computeIfAbsent(rs.getObject("property_id", UUID.class), id -> new ArrayList<>())
                    .add(new ReasonCount(rs.getString("reason"), rs.getLong("n")));
        }, (Object) ids);
        Map<UUID, List<Flag>> flags = new HashMap<>();
        jdbc.query("""
                SELECT property_id, code, detail FROM listing_flags
                WHERE resolved_at IS NULL AND property_id = ANY (?) ORDER BY created_at
                """, rs -> {
            flags.computeIfAbsent(rs.getObject("property_id", UUID.class), id -> new ArrayList<>())
                    .add(new Flag(rs.getString("code"), rs.getString("detail")));
        }, (Object) ids);

        Map<UUID, Seller> sellers = new HashMap<>();
        UUID[] owners = rows.stream().map(Row::ownerId).distinct().toArray(UUID[]::new);
        jdbc.query("""
                SELECT o.owner_id, sp.full_name, sp.seller_type,
                       (SELECT min(q.published_at) FROM properties q WHERE q.owner_id = o.owner_id) AS first_listed
                FROM unnest(?::uuid[]) AS o(owner_id)
                LEFT JOIN seller_profiles sp ON sp.user_id = o.owner_id
                """, rs -> {
            UUID owner = rs.getObject("owner_id", UUID.class);
            String sellerType = rs.getString("seller_type");
            sellers.put(owner, new Seller(owner, SellerSummary.displayName(rs.getString("full_name"),
                    sellerType == null ? SellerType.OWNER : SellerType.valueOf(sellerType)), sellerType, null,
                    instant(rs, "first_listed")));
        }, (Object) owners);

        List<Item> items = new ArrayList<>();
        for (Row row : rows) {
            Instant since = row.oldestReport() != null ? row.oldestReport() : row.oldestFlag();
            DueBy due = since == null ? null : new DueBy(since.plus(ackSla), since.plus(RESOLVE_WITHIN));
            items.add(new Item(new Listing(row.id(), row.ref(), row.title(), row.status(), row.city()),
                    sellers.get(row.ownerId()),
                    row.openReports(), reasons.getOrDefault(row.id(), List.of()), row.oldestReport(),
                    row.acknowledgedAt(), row.overdue(), flags.getOrDefault(row.id(), List.of()), due));
        }
        return items;
    }

    private static String membership(Type type) {
        return switch (type) {
            case REPORTS -> "EXISTS (SELECT 1 FROM listing_reports r WHERE r.property_id = p.id AND r.status = 'OPEN')";
            case NEW_SELLERS -> "EXISTS (SELECT 1 FROM listing_flags f WHERE f.property_id = p.id "
                    + "AND f.code = 'NEW_SELLER' AND f.resolved_at IS NULL AND f.acknowledged_at IS NULL)";
            // A flagged draft (a confirmed price warning) waits until it is published.
            case AUTO_FLAGGED -> "p.status <> 'DRAFT' AND EXISTS (SELECT 1 FROM listing_flags f "
                    + "WHERE f.property_id = p.id "
                    + "AND f.code <> 'NEW_SELLER' AND f.resolved_at IS NULL AND f.acknowledged_at IS NULL)";
        };
    }

    private record Row(UUID id, UUID ownerId, String ref, String title, String status, String city, long openReports,
            Instant oldestReport, Instant acknowledgedAt, boolean overdue, Instant oldestFlag) {
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getString("public_ref"), rs.getString("title"),
                rs.getString("status"), rs.getString("city"), rs.getLong("open_reports"),
                instant(rs, "oldest_report"), instant(rs, "acknowledged_at"),
                rs.getBoolean("report_overdue") || rs.getBoolean("flag_overdue"), instant(rs, "oldest_flag"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
