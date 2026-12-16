package com.nivas.auth;

import org.springframework.stereotype.Component;

import com.nivas.auth.domain.User;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.messaging.OutboxRecorder;

/**
 * The one place identity-service turns an account into a {@link UserChanged}.
 *
 * <p>The event contract is owned by the platform and is gaining fields this
 * round ({@code emailVerified}, the agent profile fields). Building the payload
 * here, rather than at every call site, means that change touches this class only.
 */
@Component
public class UserEvents {

    private final OutboxRecorder outbox;

    public UserEvents(OutboxRecorder outbox) {
        this.outbox = outbox;
    }

    /**
     * Records the account's current state in the outbox, inside the caller's
     * transaction. The user must be flushed first so its version is the committed one.
     *
     * @param type one of the {@code nivas.user.v1} types in {@link com.nivas.contracts.events.EventTypes}
     */
    public void publish(User user, String type) {
        outbox.record(Topics.USER, type, user.getId().toString(), user.getVersion(), payload(user));
    }

    static UserChanged payload(User user) {
        // Agent profile fields stay null until identity stores them (BE3-16).
        return new UserChanged(user.getId(), user.getEmail(), user.getFullName(), user.getPhone(),
                user.isPhoneVerified(), user.getRole(), user.isEnabled(), user.isEmailVerified(),
                null, null, null);
    }
}
