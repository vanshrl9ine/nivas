package com.nivas.savedsearch;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.savedsearch.domain.AlertFrequency;
import com.nivas.savedsearch.domain.SavedSearch;

public interface SavedSearchRepository extends JpaRepository<SavedSearch, UUID> {

    List<SavedSearch> findByUserIdOrderByCreatedAtDesc(UUID userId);

    Optional<SavedSearch> findByIdAndUserId(UUID id, UUID userId);

    boolean existsByUserIdAndName(UUID userId, String name);

    long countByUserId(UUID userId);

    /**
     * Alerting searches, oldest-alerted first, so a backlog drains fairly rather
     * than repeatedly serving whichever rows the planner happens to return.
     *
     * <p>Whether each one is actually due is decided in the domain
     * ({@link SavedSearch#isDueAt}) rather than in SQL — the interval belongs to
     * {@link AlertFrequency}, and duplicating it in a query is how the two drift
     * apart. This narrows to candidates; the entity makes the call.
     *
     * <p>One frequency at a time: INSTANT on the sweep, DAILY and WEEKLY on the
     * digest schedule. Searches with both channels off are not candidates.
     *
     * <p>Backed by {@code ix_saved_searches_due}.
     */
    @Query("""
            SELECT s FROM SavedSearch s
            WHERE s.alertFrequency = :frequency AND (s.emailAlerts = true OR s.inAppAlerts = true)
            ORDER BY s.lastAlertedAt ASC NULLS FIRST
            """)
    List<SavedSearch> findAlertCandidates(@Param("frequency") AlertFrequency frequency, Pageable pageable);

    List<SavedSearch> findByUserId(UUID userId);

    /** Every alerting search of one frequency, for a digest run. */
    @Query("""
            SELECT s.id FROM SavedSearch s
            WHERE s.alertFrequency = :frequency AND (s.emailAlerts = true OR s.inAppAlerts = true)
            ORDER BY s.lastAlertedAt ASC NULLS FIRST
            """)
    List<UUID> findAlertCandidateIds(@Param("frequency") AlertFrequency frequency);

    long countByAlertFrequencyNot(AlertFrequency frequency);

    /**
     * INSTANT searches that could match a listing in {@code city}: those for that
     * city, and those with no city at all.
     *
     * <p>The one place the criteria stop being opaque to SQL, which is what the
     * {@code jsonb} column was chosen for. Narrowing by city in the database
     * means a listing going live in Pune never deserialises Bengaluru's searches;
     * the remaining criteria are checked in memory by {@code InstantAlertMatcher}.
     * Backed by {@code ix_saved_searches_instant_city}.
     *
     * @param city lower-cased; pass an empty string for a listing with no city
     */
    @Query(value = """
            SELECT * FROM saved_searches
            WHERE alert_frequency = 'INSTANT' AND (email_alerts OR in_app_alerts)
              AND (NULLIF(btrim(criteria ->> 'city'), '') IS NULL OR lower(btrim(criteria ->> 'city')) = :city)
            """, nativeQuery = true)
    List<SavedSearch> findInstantCandidates(@Param("city") String city);
}
