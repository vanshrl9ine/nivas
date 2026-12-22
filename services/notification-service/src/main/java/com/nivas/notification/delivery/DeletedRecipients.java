package com.nivas.notification.delivery;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Recipients who deleted their account (F-31): their messages and preferences go,
 * and nothing new is stored for them.
 */
@Repository
public class DeletedRecipients {

    private final JdbcClient jdbc;

    public DeletedRecipients(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Call before storing something for {@code userId}, in the same transaction.
     * The row lock makes a deletion wait for that transaction, and so delete what it stored.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean contains(UUID userId) {
        return jdbc.sql("SELECT deleted FROM recipient_contacts WHERE user_id = :id FOR SHARE").param("id", userId)
                .query(Boolean.class).optional().orElse(false);
    }

    /**
     * Call after {@link RecipientContacts#apply}, which locks the row. Safe to repeat.
     * Messages to other people that name this person (an enquiry to a seller) stay,
     * as the privacy policy says.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void erase(UUID userId) {
        // in_app_notifications go with their deliveries (ON DELETE CASCADE).
        jdbc.sql("DELETE FROM notification_deliveries WHERE recipient_id = :id").param("id", userId).update();
        jdbc.sql("DELETE FROM notification_preferences WHERE user_id = :id").param("id", userId).update();
    }
}
