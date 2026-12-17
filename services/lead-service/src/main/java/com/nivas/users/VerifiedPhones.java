package com.nivas.users;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nivas.users.UserContacts.UserContact;

/**
 * "Does this account have a verified phone?" without trusting a stale replica
 * (DEC-108 b, W3-QA1-BE3-3). The replica answers yes on its own. When it says
 * no, identity is asked; when identity says yes, the replica is read again
 * until the {@code user.updated} event has brought the number, because the
 * number itself is only ever on the event, never in identity's answer.
 */
@Component
public class VerifiedPhones {

    private static final Logger log = LoggerFactory.getLogger(VerifiedPhones.class);

    /** Identity says verified, but the replica has not caught up in time: try again shortly. */
    public static class ReplicaBehind extends RuntimeException {
        ReplicaBehind(UUID userId) {
            super("The user replica has not yet received the verified phone of " + userId);
        }
    }

    private final UserContacts users;
    private final IdentityPhoneVerification identity;
    private final PhoneCheckProperties properties;

    public VerifiedPhones(UserContacts users, IdentityPhoneVerification identity, PhoneCheckProperties properties) {
        this.users = users;
        this.identity = identity;
        this.properties = properties;
    }

    /**
     * The enabled account with its verified phone, or empty when it has none.
     *
     * @throws ReplicaBehind when identity says the phone is verified but the
     *                       replica does not show it within the wait
     */
    public Optional<UserContact> find(UUID userId) {
        Optional<UserContact> replica = users.find(userId).filter(VerifiedPhones::usable);
        if (replica.isPresent() || !identity.verifiedNow(userId)) {
            return replica;
        }
        Instant deadline = Instant.now().plus(properties.replicaWait());
        while (Instant.now().isBefore(deadline)) {
            try {
                Thread.sleep(properties.pollInterval());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
            replica = users.find(userId).filter(VerifiedPhones::usable);
            if (replica.isPresent()) {
                return replica;
            }
        }
        log.warn("Identity says user {} has a verified phone, but the replica has not caught up", userId);
        throw new ReplicaBehind(userId);
    }

    private static boolean usable(UserContact contact) {
        return contact.enabled() && contact.hasVerifiedPhone();
    }
}
