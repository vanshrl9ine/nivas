package com.nivas.users;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.shortlist.pricewatch.PriceDropAlerts;

/**
 * Accounts their owners have deleted: deletes what this service holds for the
 * person, and remembers the id so that nothing is saved for them again. Their
 * access token stays valid for up to 15 minutes, and a view or an alert may
 * still be on its way.
 *
 * <p>Locality reviews stay: they are public statements about a place, not saved
 * data, and their author's name is already replaced through {@code reviewer_names}.
 */
@Component
public class DeletedUsers {

    private final JdbcClient jdbc;
    private final PriceDropAlerts priceDropAlerts;

    public DeletedUsers(JdbcClient jdbc, PriceDropAlerts priceDropAlerts) {
        this.jdbc = jdbc;
        this.priceDropAlerts = priceDropAlerts;
    }

    public boolean contains(UUID userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM deleted_users WHERE user_id = :u)").param("u", userId)
                .query(Boolean.class).single();
    }

    /**
     * Call first in a transaction that saves something for {@code userId}. The
     * shared lock makes a deletion wait for that transaction, and so delete its row.
     *
     * @throws BadCredentialsException (401, as identity-service answers) when the account is deleted
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void refuse(UUID userId) {
        jdbc.sql("SELECT pg_advisory_xact_lock_shared(hashtext(:key))").param("key", key(userId))
                .query(Object.class).single();
        if (contains(userId)) {
            throw new BadCredentialsException("This account no longer exists");
        }
    }

    /** Safe to repeat. */
    @Transactional
    public void erase(UUID userId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:key))").param("key", key(userId))
                .query(Object.class).single();
        jdbc.sql("INSERT INTO deleted_users (user_id) VALUES (:u) ON CONFLICT DO NOTHING").param("u", userId)
                .update();
        jdbc.sql("DELETE FROM shortlists WHERE user_id = :u").param("u", userId).update();
        // Before the exposures: this waits for an alert of these searches that is being recorded.
        jdbc.sql("DELETE FROM saved_searches WHERE user_id = :u").param("u", userId).update();
        jdbc.sql("DELETE FROM alert_sponsor_exposures WHERE user_id = :u").param("u", userId).update();
        priceDropAlerts.forget(userId);
    }

    private static String key(UUID userId) {
        return "saved-data:" + userId;
    }
}
