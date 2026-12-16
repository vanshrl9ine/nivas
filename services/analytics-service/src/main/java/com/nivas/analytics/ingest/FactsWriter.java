package com.nivas.analytics.ingest;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.common.Slugs;
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.PropertyStatus;

/**
 * The write side of the analytics read model.
 *
 * <p>Every statement is a single upsert, so two consumers racing on the same row
 * (a view and a snapshot for one listing, say) are serialised by Postgres rather
 * than by a read-modify-write in Java that could lose an update.
 *
 * <p>Runs inside the listener's transaction ({@code MANDATORY}) so the inbox row
 * and these writes commit or roll back together.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class FactsWriter {

    private final JdbcClient jdbc;

    public FactsWriter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if this snapshot was newer than what was stored and was applied */
    public boolean applySnapshot(ListingSnapshot s) {
        Integer area = s.carpetAreaSqft() != null ? s.carpetAreaSqft() : s.builtUpAreaSqft();
        return jdbc.sql("""
                INSERT INTO listing_facts (listing_id, owner_id, status, title, listing_type, property_type,
                        bedrooms, city, locality_id, locality_name, area_sqft, price, price_per_sqft,
                        quality_score, verified, view_count, published_at, listing_created_at, version, updated_at,
                        ref, slug, city_slug)
                VALUES (:id, :ownerId, :status, :title, :listingType, :propertyType,
                        :bedrooms, :city, :localityId, :localityName, :area, :price, :pricePerSqft,
                        :quality, :verified, :viewCount, :publishedAt, :createdAt, :version, now(),
                        :ref, :slug, :citySlug)
                ON CONFLICT (listing_id) DO UPDATE SET
                        owner_id = EXCLUDED.owner_id,
                        status = EXCLUDED.status,
                        title = EXCLUDED.title,
                        listing_type = EXCLUDED.listing_type,
                        property_type = EXCLUDED.property_type,
                        bedrooms = EXCLUDED.bedrooms,
                        city = EXCLUDED.city,
                        locality_id = EXCLUDED.locality_id,
                        locality_name = EXCLUDED.locality_name,
                        area_sqft = EXCLUDED.area_sqft,
                        price = EXCLUDED.price,
                        price_per_sqft = EXCLUDED.price_per_sqft,
                        quality_score = EXCLUDED.quality_score,
                        verified = EXCLUDED.verified,
                        view_count = EXCLUDED.view_count,
                        published_at = EXCLUDED.published_at,
                        listing_created_at = EXCLUDED.listing_created_at,
                        version = EXCLUDED.version,
                        updated_at = now(),
                        ref = EXCLUDED.ref,
                        slug = EXCLUDED.slug,
                        city_slug = EXCLUDED.city_slug
                -- Strictly newer only. The same version arriving twice (an index
                -- rebuild republishes snapshots) carries the same state, and an
                -- older one arriving late must not undo a newer one.
                WHERE listing_facts.version < EXCLUDED.version
                """)
                .param("id", s.id())
                .param("ownerId", s.ownerId())
                .param("status", s.status() == null ? null : s.status().name())
                .param("title", s.title())
                .param("listingType", s.listingType() == null ? null : s.listingType().name())
                .param("propertyType", s.propertyType() == null ? null : s.propertyType().name())
                .param("bedrooms", s.bedrooms())
                .param("city", s.city())
                .param("localityId", s.localityId())
                .param("localityName", s.localityName())
                .param("area", area)
                .param("price", s.price())
                .param("pricePerSqft", s.pricePerSqft())
                .param("quality", s.qualityScore())
                .param("verified", s.verified())
                .param("viewCount", s.viewCount())
                .param("publishedAt", timestamp(s.publishedAt()))
                .param("createdAt", timestamp(s.createdAt()))
                .param("version", s.version())
                .param("ref", s.ref())
                .param("slug", slugOf(s))
                .param("citySlug", citySlugOf(s))
                .update() == 1;
    }

    /**
     * Whether the listing could be served on the snapshot's day (IST), for the
     * delivery report (BE2-16). Every snapshot writes its day; a later version
     * on the same day wins, so a listing closed in the afternoon reads as not
     * eligible that day.
     */
    public void recordStatusDay(ListingSnapshot s, LocalDate day) {
        jdbc.sql("""
                INSERT INTO listing_status_days (listing_id, day, eligible, version)
                VALUES (:id, :day, :eligible, :version)
                ON CONFLICT (listing_id, day) DO UPDATE SET eligible = EXCLUDED.eligible, version = EXCLUDED.version
                WHERE listing_status_days.version <= EXCLUDED.version
                """)
                .param("id", s.id())
                .param("day", day)
                .param("eligible", s.status() == PropertyStatus.ACTIVE)
                .param("version", s.version())
                .update();
    }

    /** The city slug, derived from the city name until listing-service sends it (BE1-02). */
    static String citySlugOf(ListingSnapshot s) {
        if (s.citySlug() != null && !s.citySlug().isBlank()) {
            return s.citySlug();
        }
        String derived = Slugs.slugify(s.city());
        return derived.isEmpty() ? null : derived;
    }

    /** The URL slug, derived the way listing-service makes it until it is sent. */
    static String slugOf(ListingSnapshot s) {
        if (s.slug() != null && !s.slug().isBlank()) {
            return s.slug();
        }
        String citySlug = citySlugOf(s);
        String localityUrlSlug = s.localityUrlSlug();
        if (localityUrlSlug == null && s.localitySlug() != null && citySlug != null
                && s.localitySlug().startsWith(citySlug + "-")) {
            localityUrlSlug = s.localitySlug().substring(citySlug.length() + 1);
        }
        return Slugs.listingSlug(s.bedrooms(), s.propertyType(), s.listingType(), localityUrlSlug, citySlug);
    }

    public void countView(UUID listingId, UUID ownerId, LocalDate day) {
        jdbc.sql("""
                INSERT INTO listing_view_daily (listing_id, day, owner_id, views) VALUES (:id, :day, :ownerId, 1)
                ON CONFLICT (listing_id, day) DO UPDATE SET views = listing_view_daily.views + 1
                """)
                .param("id", listingId)
                .param("day", day)
                .param("ownerId", ownerId)
                .update();
    }

    /** The owner of a listing we have a snapshot for, when an event left it out. */
    public UUID ownerOf(UUID listingId) {
        return jdbc.sql("SELECT owner_id FROM listing_facts WHERE listing_id = :id")
                .param("id", listingId)
                .query(UUID.class)
                .optional()
                .orElse(null);
    }

    /**
     * Records a lead event.
     *
     * <p>The first event seen for a lead inserts its row and counts it on the
     * day it was created; every later one only moves status forward and fills
     * in the first response time. That makes the daily count independent of
     * which event type arrives first.
     *
     * @return true if this was the first time the lead was seen
     */
    public boolean applyLead(LeadEvent lead, Instant occurredAt, LocalDate createdDay) {
        Instant createdAt = lead.createdAt() != null ? lead.createdAt() : occurredAt;
        boolean inserted = jdbc.sql("""
                INSERT INTO lead_facts (lead_id, listing_id, owner_id, status, created_at, first_responded_at,
                        last_event_at, last_version, source)
                VALUES (:leadId, :listingId, :ownerId, :status, :createdAt, :firstRespondedAt, :occurredAt,
                        :version, :source)
                ON CONFLICT (lead_id) DO NOTHING
                """)
                .param("leadId", lead.leadId())
                .param("listingId", lead.listingId())
                .param("ownerId", lead.ownerId())
                .param("status", lead.status() == null ? "NEW" : lead.status())
                .param("createdAt", timestamp(createdAt))
                .param("firstRespondedAt", timestamp(lead.firstRespondedAt()))
                .param("occurredAt", timestamp(occurredAt))
                .param("version", lead.version())
                // How it was made (BE2-28): an enquiry or a contact reveal.
                .param("source", lead.source().name())
                .update() == 1;

        if (inserted) {
            jdbc.sql("""
                    INSERT INTO listing_lead_daily (listing_id, day, owner_id, leads) VALUES (:id, :day, :ownerId, 1)
                    ON CONFLICT (listing_id, day) DO UPDATE SET leads = listing_lead_daily.leads + 1
                    """)
                    .param("id", lead.listingId())
                    .param("day", createdDay)
                    .param("ownerId", lead.ownerId())
                    .update();
            return true;
        }

        jdbc.sql("""
                UPDATE lead_facts SET
                    -- Newest wins: by the lead's version when the event has
                    -- one, by timestamp only for an unversioned (old) event.
                    status = CASE WHEN :status IS NOT NULL AND (
                                      (:version > 0 AND :version > last_version)
                                      OR (:version = 0 AND last_version = 0 AND last_event_at <= :occurredAt))
                                  THEN :status ELSE status END,
                    last_version = greatest(last_version, :version),
                    last_event_at = greatest(last_event_at, :occurredAt),
                    first_responded_at = coalesce(first_responded_at, :firstRespondedAt)
                WHERE lead_id = :leadId
                """)
                .param("leadId", lead.leadId())
                .param("status", new SqlParameterValue(Types.VARCHAR, lead.status()))
                .param("occurredAt", timestamp(occurredAt))
                .param("firstRespondedAt", timestamp(lead.firstRespondedAt()))
                .param("version", lead.version())
                .update();
        return false;
    }

    /**
     * Typed explicitly: the driver cannot bind {@link Instant}, and a bare null
     * in a {@code coalesce} leaves Postgres unable to infer the type.
     */
    private static SqlParameterValue timestamp(Instant instant) {
        return new SqlParameterValue(Types.TIMESTAMP_WITH_TIMEZONE,
                instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
