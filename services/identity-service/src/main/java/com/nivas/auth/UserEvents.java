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

    /**
     * A disabled account (deactivated by an admin, or deleted) goes out with its
     * contact details scrubbed: no email, no phone, nothing verified. Replicas
     * overwrite what they held, so no other service keeps a way to reach
     * someone who can no longer use Nivas. A deleted account's name is already
     * {@link User#DELETED_NAME}, and {@code deleted} tells the other services to
     * delete what they hold for that person; a deactivated one keeps its data.
     */
    static UserChanged payload(User user) {
        boolean scrub = !user.isEnabled();
        // The agent profile (BE3-16) is public on listings, but goes with the rest when disabled.
        return new UserChanged(user.getId(), scrub ? null : user.getEmail(), user.getFullName(),
                scrub ? null : user.getPhone(), !scrub && user.isPhoneVerified(), user.getRole(), user.isEnabled(),
                !scrub && user.isEmailVerified(), scrub ? null : user.getAgencyName(),
                scrub ? null : user.getAgentReraNumber(), scrub ? null : user.getAgentReraState(),
                user.isDeleted());
    }
}
