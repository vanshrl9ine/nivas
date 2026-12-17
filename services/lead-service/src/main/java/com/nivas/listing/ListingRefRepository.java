package com.nivas.listing;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.contracts.events.ListingSnapshot;

public interface ListingRefRepository extends JpaRepository<ListingRef, UUID> {

    /**
     * Inserts or advances the replica row, never rewinds it.
     *
     * <p>One statement rather than find-then-save because two writers race here:
     * the Kafka consumer and the synchronous fallback in {@link ListingDirectory}.
     * Find-then-save would let both insert (primary key violation) or let an
     * older snapshot overwrite a newer one. The {@code WHERE} on the conflict
     * branch makes "newest version wins" hold whatever order they commit in.
     *
     * @return 1 if the row was written, 0 if the held version was already as new
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            INSERT INTO listing_ref (id, owner_id, title, city, status, seller_type, version, updated_at,
                                     ref, slug, locality_name, price, cover_image_url)
            VALUES (:id, :ownerId, :title, :city, :status, :sellerType, :version, now(),
                    :ref, :slug, :localityName, :price, :coverImageUrl)
            ON CONFLICT (id) DO UPDATE SET
                owner_id = EXCLUDED.owner_id,
                title = EXCLUDED.title,
                city = EXCLUDED.city,
                status = EXCLUDED.status,
                seller_type = EXCLUDED.seller_type,
                ref = EXCLUDED.ref,
                slug = EXCLUDED.slug,
                locality_name = EXCLUDED.locality_name,
                price = EXCLUDED.price,
                cover_image_url = EXCLUDED.cover_image_url,
                version = EXCLUDED.version,
                updated_at = now()
            WHERE listing_ref.version < EXCLUDED.version
            """, nativeQuery = true)
    int upsert(@Param("id") UUID id, @Param("ownerId") UUID ownerId, @Param("title") String title,
            @Param("city") String city, @Param("status") String status, @Param("sellerType") String sellerType,
            @Param("version") long version, @Param("ref") String ref, @Param("slug") String slug,
            @Param("localityName") String localityName, @Param("price") java.math.BigDecimal price,
            @Param("coverImageUrl") String coverImageUrl);

    default int upsert(ListingSnapshot snapshot) {
        return upsert(snapshot.id(), snapshot.ownerId(), truncate(snapshot.title(), 180),
                truncate(snapshot.city(), 80), snapshot.status().name(),
                snapshot.sellerType() == null ? null : snapshot.sellerType().name(), snapshot.version(),
                truncate(snapshot.ref(), 16), truncate(snapshot.slug(), 200), truncate(snapshot.localityName(), 120),
                snapshot.price(), truncate(snapshot.coverImageUrl(), 500));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }
}
