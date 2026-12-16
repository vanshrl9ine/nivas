package com.nivas.admin;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.auth.UserEvents;
import com.nivas.auth.UserRepository;
import com.nivas.auth.domain.User;
import com.nivas.contracts.events.EventTypes;

/**
 * Re-sends every account as {@code user.updated} through the outbox, so the
 * user replicas that other services build from {@code nivas.user.v1} (lead's
 * {@code user_contacts}, listing's {@code seller_profiles}) fill on a database
 * that had accounts before those replicas existed (B3-W1-2; runbook
 * launch-backfill). Safe to repeat: each event carries the account's current
 * state and version, and consumers keep the newest.
 *
 * <p>500 accounts per transaction, keyset by id, so a large table never holds
 * one long transaction and a crash part-way leaves what was done published.
 * Disabled accounts go out scrubbed, as always ({@link UserEvents#publish}).
 */
@Component
public class UserRepublisher {

    private static final Logger log = LoggerFactory.getLogger(UserRepublisher.class);
    /** Below every id in PostgreSQL's order (bytes, unsigned), which the keyset follows; not Java's signed order. */
    private static final UUID FIRST = new UUID(0L, 0L);

    public record Result(int published) {
    }

    private final UserRepository users;
    private final UserEvents events;
    private final TransactionTemplate transactions;

    public UserRepublisher(UserRepository users, UserEvents events, TransactionTemplate transactions) {
        this.users = users;
        this.events = events;
        this.transactions = transactions;
    }

    /** @param requestedBy for the log line only (an admin id or a service name) */
    public Result republishAll(String requestedBy) {
        int published = 0;
        UUID after = null;
        while (true) {
            UUID from = after;
            List<UUID> batch = transactions.execute(status -> {
                List<User> page = from == null ? users.findTop500ByIdGreaterThanOrderByIdAsc(FIRST)
                        : users.findTop500ByIdGreaterThanOrderByIdAsc(from);
                page.forEach(user -> events.publish(user, EventTypes.USER_UPDATED));
                return page.stream().map(User::getId).toList();
            });
            if (batch == null || batch.isEmpty()) {
                break;
            }
            published += batch.size();
            after = batch.getLast();
        }
        log.info("Republished {} account(s) to nivas.user.v1 (requested by {})", published, requestedBy);
        return new Result(published);
    }
}
