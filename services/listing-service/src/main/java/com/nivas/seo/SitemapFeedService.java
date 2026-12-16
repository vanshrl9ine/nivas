package com.nivas.seo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.ListingSlugs;
import com.nivas.common.Slugs;
import com.nivas.common.exception.ApiException;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.place.PlaceDirectory;

/**
 * The listing part of the sitemap (§3.3, BE1-06).
 *
 * <p>Members are ACTIVE listings in an active registry city. A listing's shard
 * is {@code listing_no / 10000}; the number is fixed at insert and never reused,
 * so a listing never moves between shards and new listings fill the last ones.
 * Plain SQL rather than entities: a shard is up to 10,000 rows and needs only
 * a handful of columns.
 */
@Service
public class SitemapFeedService {

    public static final int SHARD_SIZE = 10_000;
    static final int MAX_IMAGES = 5;

    /** The membership rule, shared by the index and the shards so their counts agree. */
    private static final String MEMBERS = """
            FROM properties p
            WHERE p.status = 'ACTIVE'
              AND p.public_ref IS NOT NULL
              AND p.city IN (SELECT c.name FROM cities c WHERE c.active)
            """;

    public record Index(int shardSize, List<Shard> shards) {
    }

    public record Shard(long shard, long count, Instant lastModified) {
    }

    public record ShardPage(long shard, List<Item> items) {
    }

    public record Item(String ref, String slug, PropertyType propertyType, ListingType listingType,
            SellerType sellerType, Instant lastModified, List<String> images) {
    }

    /** 404 {@code shard_not_found}: the shard has no members (or never existed). */
    public static final class ShardNotFound extends ApiException {
        public ShardNotFound() {
            super(HttpStatus.NOT_FOUND, "shard_not_found", "No such shard");
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final PlaceDirectory places;

    public SitemapFeedService(NamedParameterJdbcTemplate jdbc, PlaceDirectory places) {
        this.jdbc = jdbc;
        this.places = places;
    }

    @Transactional(readOnly = true)
    public Index index() {
        List<Shard> shards = jdbc.query("SELECT p.listing_no / :size AS shard, count(*) AS n, "
                + "max(p.updated_at) AS last_modified " + MEMBERS + " GROUP BY 1 ORDER BY 1",
                new MapSqlParameterSource("size", SHARD_SIZE),
                (rs, row) -> new Shard(rs.getLong("shard"), rs.getLong("n"), instant(rs, "last_modified")));
        return new Index(SHARD_SIZE, shards);
    }

    @Transactional(readOnly = true)
    public ShardPage shard(long shard) {
        if (shard < 0 || shard > Long.MAX_VALUE / SHARD_SIZE - 1) {
            throw new ShardNotFound();
        }
        MapSqlParameterSource range = new MapSqlParameterSource()
                .addValue("from", shard * SHARD_SIZE)
                .addValue("to", (shard + 1) * SHARD_SIZE);
        String inShard = MEMBERS + " AND p.listing_no >= :from AND p.listing_no < :to";

        Map<UUID, List<String>> images = new HashMap<>();
        jdbc.query("SELECT i.property_id, i.url FROM property_images i WHERE i.property_id IN (SELECT p.id "
                + inShard + ") ORDER BY i.property_id, i.position", range, rs -> {
                    List<String> urls = images.computeIfAbsent(rs.getObject("property_id", UUID.class),
                            id -> new ArrayList<>(MAX_IMAGES));
                    if (urls.size() < MAX_IMAGES) {
                        urls.add(rs.getString("url"));
                    }
                });

        List<Item> items = jdbc.query("SELECT p.id, p.public_ref, p.bedrooms, p.property_type, p.listing_type, "
                + "p.city, p.locality_id, p.updated_at, "
                + "(SELECT s.seller_type FROM seller_profiles s WHERE s.user_id = p.owner_id) AS seller_type "
                + inShard + " ORDER BY p.listing_no", range, (rs, row) -> item(rs, images));
        if (items.isEmpty()) {
            throw new ShardNotFound();
        }
        return new ShardPage(shard, items);
    }

    private Item item(ResultSet rs, Map<UUID, List<String>> images) throws SQLException {
        UUID id = rs.getObject("id", UUID.class);
        PropertyType propertyType = PropertyType.valueOf(rs.getString("property_type"));
        ListingType listingType = ListingType.valueOf(rs.getString("listing_type"));
        Integer bedrooms = rs.getObject("bedrooms", Integer.class);
        ListingSlugs.Place place = ListingSlugs.placeOf(rs.getString("city"),
                rs.getObject("locality_id", UUID.class), places);
        String sellerType = rs.getString("seller_type");
        return new Item(rs.getString("public_ref"),
                Slugs.listingSlug(bedrooms, propertyType, listingType, place.localityUrlSlug(), place.citySlug()),
                propertyType, listingType,
                // Before the seller's profile is replicated the listing reads as an owner's (DEC-38).
                sellerType == null ? SellerType.OWNER : SellerType.valueOf(sellerType),
                instant(rs, "updated_at"),
                List.copyOf(images.getOrDefault(id, List.of())));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        java.sql.Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
