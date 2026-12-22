package com.nivas.lead;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.lead.crm.LeadStatsRow;
import com.nivas.lead.domain.Lead;
import com.nivas.lead.domain.LeadStatus;

public interface LeadRepository extends JpaRepository<Lead, UUID> {

    /**
     * A retry of the same request: same key, from the same person, about the
     * same listing. Backed by {@code uq_leads_idempotency} (V2).
     */
    @EntityGraph(attributePaths = { "listing" })
    Optional<Lead> findByListingIdAndDedupeKeyAndIdempotencyKey(UUID listingId, String dedupeKey,
            String idempotencyKey);

    @EntityGraph(attributePaths = { "listing" })
    @Query("SELECT l FROM Lead l WHERE l.id = :id")
    Optional<Lead> findWithListing(@Param("id") UUID id);

    /** The natural-key duplicate check; see {@link LeadDedupe}. */
    @EntityGraph(attributePaths = { "listing" })
    Optional<Lead> findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(UUID listingId,
            String dedupeKey, Instant since);

    @EntityGraph(attributePaths = { "listing" })
    Page<Lead> findByListingIdOrderByCreatedAtDesc(UUID listingId, Pageable pageable);

    /** Every lead across all of an owner's listings — the owner's inbox. */
    @EntityGraph(attributePaths = { "listing" })
    @Query(value = "SELECT l FROM Lead l WHERE l.listing.ownerId = :ownerId ORDER BY l.createdAt DESC, l.id",
            countQuery = "SELECT count(l) FROM Lead l WHERE l.listing.ownerId = :ownerId")
    Page<Lead> findByOwnerId(@Param("ownerId") UUID ownerId, Pageable pageable);

    /**
     * The enquiries a signed-in user has sent, newest first. Anonymous enquiries
     * are not matched by email or phone: anyone can type someone else's address,
     * and this list must only show what the account itself sent.
     */
    @EntityGraph(attributePaths = { "listing" })
    @Query(value = "SELECT l FROM Lead l WHERE l.seekerId = :seekerId ORDER BY l.createdAt DESC, l.id",
            countQuery = "SELECT count(l) FROM Lead l WHERE l.seekerId = :seekerId")
    Page<Lead> findBySeekerId(@Param("seekerId") UUID seekerId, Pageable pageable);

    /** Follow-ups that are due, soonest-overdue first. */
    @EntityGraph(attributePaths = { "listing" })
    @Query(value = """
            SELECT l FROM Lead l WHERE l.listing.ownerId = :ownerId
              AND l.followUpAt IS NOT NULL AND l.followUpAt <= :now
            ORDER BY l.followUpAt, l.id""",
            countQuery = """
            SELECT count(l) FROM Lead l WHERE l.listing.ownerId = :ownerId
              AND l.followUpAt IS NOT NULL AND l.followUpAt <= :now""")
    Page<Lead> findDueFollowUps(@Param("ownerId") UUID ownerId, @Param("now") Instant now, Pageable pageable);

    /** Every scheduled follow-up, due or not. */
    @EntityGraph(attributePaths = { "listing" })
    @Query(value = """
            SELECT l FROM Lead l WHERE l.listing.ownerId = :ownerId AND l.followUpAt IS NOT NULL
            ORDER BY l.followUpAt, l.id""",
            countQuery = """
            SELECT count(l) FROM Lead l WHERE l.listing.ownerId = :ownerId AND l.followUpAt IS NOT NULL""")
    Page<Lead> findFollowUps(@Param("ownerId") UUID ownerId, Pageable pageable);

    /**
     * Claims a batch of due, un-sent reminders.
     *
     * <p>{@code SKIP LOCKED} lets several instances run the job at once without
     * double-sending: each claims different rows, and a row stays claimed until
     * the transaction that marks it notified commits.
     */
    @Query(value = """
            SELECT id FROM leads
            WHERE follow_up_at IS NOT NULL AND follow_up_at <= :now AND follow_up_notified_at IS NULL
            ORDER BY follow_up_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED""", nativeQuery = true)
    List<UUID> claimDueReminders(@Param("now") Instant now, @Param("limit") int limit);

    @EntityGraph(attributePaths = { "listing" })
    @Query("SELECT l FROM Lead l WHERE l.id IN :ids")
    List<Lead> findAllWithListing(@Param("ids") List<UUID> ids);

    @Query("""
            SELECT new com.nivas.lead.crm.LeadStatsRow(l.status, l.createdAt, l.firstRespondedAt)
            FROM Lead l WHERE l.listing.ownerId = :ownerId AND l.createdAt >= :since""")
    List<LeadStatsRow> statsRows(@Param("ownerId") UUID ownerId, @Param("since") Instant since);

    /**
     * Deletes up to {@code limit} leads created before {@code cutoff}, oldest
     * first. Their notes go with them (ON DELETE CASCADE).
     *
     * @return how many were deleted
     */
    @Modifying
    @Query(value = """
            DELETE FROM leads WHERE id = ANY (ARRAY(
                SELECT id FROM leads WHERE created_at < :cutoff
                ORDER BY created_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED))""", nativeQuery = true)
    int deleteCreatedBefore(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

    long countByListingIdAndStatus(UUID listingId, LeadStatus status);
}
