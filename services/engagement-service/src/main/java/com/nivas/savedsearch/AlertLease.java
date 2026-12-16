package com.nivas.savedsearch;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * One instance at a time per saved search (review B3-W2-4). {@link #take} is a
 * single atomic UPDATE, so it needs no transaction held across the search
 * call: the instance whose UPDATE matches the row works on it, any other skips
 * it. The lease expires on its own if the holder dies. Taking it also checks
 * the watermark the caller read, so an instance holding a stale copy (the
 * other instance alerted it meanwhile) skips the search instead of re-running it.
 * Times are the database's, so instances with skewed clocks agree.
 */
@Component
public class AlertLease {

    /** Far longer than one search call and alert; short enough that a crashed holder blocks one run at most. */
    static final Duration TTL = Duration.ofMinutes(5);

    private final JdbcClient jdbc;

    public AlertLease(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @param watermark the {@code last_alerted_at} the caller read (null if never alerted) */
    public boolean take(UUID savedSearchId, Instant watermark) {
        return jdbc.sql("""
                UPDATE saved_searches SET alert_lease_until = now() + make_interval(secs => :ttl)
                WHERE id = :id
                  AND (alert_lease_until IS NULL OR alert_lease_until < now())
                  AND last_alerted_at IS NOT DISTINCT FROM CAST(:seen AS timestamptz)""")
                .param("ttl", TTL.toSeconds())
                .param("id", savedSearchId)
                .param("seen", watermark == null ? null : watermark.atOffset(ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE)
                .update() == 1;
    }

    public void release(UUID savedSearchId) {
        jdbc.sql("UPDATE saved_searches SET alert_lease_until = NULL WHERE id = :id")
                .param("id", savedSearchId).update();
    }
}
