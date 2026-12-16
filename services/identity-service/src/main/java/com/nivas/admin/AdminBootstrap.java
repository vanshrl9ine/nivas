package com.nivas.admin;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.auth.UserEvents;
import com.nivas.auth.domain.User;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.identity.Role;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

/**
 * Makes the accounts named in {@code NIVAS_ADMIN_EMAILS} administrators, and
 * only those, every time tokens are issued.
 *
 * <p>There is no other way to become ADMIN: self-registration cannot ask for it
 * and no endpoint grants it. Checking at every sign-in and refresh, not once at
 * startup, means removing an address takes effect the next time that person's
 * tokens are renewed (at most one access-token lifetime), and adding one needs
 * no restart of anything but this service's configuration.
 *
 * <p>Rules:
 * <ul>
 * <li>A listed address whose account has verified its email is promoted to
 * ADMIN. Unverified accounts are not: anyone can register an address they do
 * not own, and must not be able to claim the admin's before the admin does.
 * On local, CI and test stacks only ({@code NIVAS_ENV=local|ci|test}) the
 * requirement can be switched off ({@code NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL=false}).</li>
 * <li>An account this bootstrap promoted, and which no longer qualifies, goes
 * back to the role it had before.</li>
 * <li>An ADMIN the bootstrap did not create (none exist today) is left alone;
 * this class only undoes its own grants.</li>
 * <li>Every change is written to {@code admin_audit} and published as
 * {@code user.updated}, both in the sign-in's transaction.</li>
 * </ul>
 */
@Component
public class AdminBootstrap {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final Set<String> adminEmails;
    private final boolean requireVerifiedEmail;
    private final AdminAudit audit;
    private final UserEvents events;
    private final EntityManager entityManager;

    public AdminBootstrap(AdminBootstrapProperties properties,
            // The platform's environment name; NIVAS_ENV directly until the
            // platform defines a shared property for it. Unset stays empty here
            // (not "local"), so a stack that forgets it is treated as real.
            @Value("${nivas.env:${NIVAS_ENV:}}") String environment,
            AdminAudit audit, UserEvents events, EntityManager entityManager) {
        this.adminEmails = properties.normalisedEmails();
        boolean waivable = waiverAllowedIn(environment);
        if (!waivable && !properties.requireVerifiedEmail()) {
            log.warn("NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL=false is ignored unless NIVAS_ENV is local, ci or test; "
                    + "admin accounts must verify their email");
        }
        this.requireVerifiedEmail = !waivable || properties.requireVerifiedEmail();
        this.audit = audit;
        this.events = events;
        this.entityManager = entityManager;
        // The count only: the addresses are personal data and stay out of logs.
        log.info("Admin bootstrap: {} address(es) configured, verified email {}", adminEmails.size(),
                requireVerifiedEmail ? "required" : "not required");
    }

    /**
     * Fail safe (review B3-W0-2, same rule as T-10): the verified-email waiver
     * is honoured only on a stack that says it is local, CI or a test run.
     * Staging, UAT, production, any other name and an unset NIVAS_ENV all
     * require verification.
     */
    static boolean waiverAllowedIn(String environment) {
        String env = environment == null ? "" : environment.trim().toLowerCase(Locale.ROOT);
        return env.equals("local") || env.equals("ci") || env.equals("test");
    }

    /**
     * Brings the account's role in line with the configured list. Called with
     * a managed user, inside the transaction that is about to issue its tokens.
     *
     * @return the same user, with its role possibly changed
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public User reconcile(User user) {
        if (!needsChange(user)) {
            return user;
        }
        // Two sign-ins of the same account at once must not both promote it
        // (or both demote it): lock the row, re-read it, and decide again.
        entityManager.refresh(user, LockModeType.PESSIMISTIC_WRITE);
        if (qualifies(user) && user.getRole() != Role.ADMIN) {
            promote(user);
        } else if (!qualifies(user) && user.getRole() == Role.ADMIN) {
            bootstrapGrant(user).ifPresent(grant -> demote(user, grant));
        }
        return user;
    }

    /** Cheap check, no lock and (for anyone but an ADMIN) no query. */
    private boolean needsChange(User user) {
        if (qualifies(user)) {
            return user.getRole() != Role.ADMIN;
        }
        return user.getRole() == Role.ADMIN && bootstrapGrant(user).isPresent();
    }

    boolean qualifies(User user) {
        return user.getEmail() != null
                && adminEmails.contains(User.normaliseEmail(user.getEmail()))
                && (user.isEmailVerified() || !requireVerifiedEmail);
    }

    /** The bootstrap's own grant, if it is the reason this account is ADMIN now. */
    private Optional<AdminAudit.Entry> bootstrapGrant(User user) {
        return audit.lastBootstrapChange(user.getId())
                .filter(entry -> AdminAudit.ADMIN_GRANTED.equals(entry.action()));
    }

    private void promote(User user) {
        Role previous = user.getRole();
        user.setRole(Role.ADMIN);
        entityManager.flush();
        audit.recordSystem(AdminAudit.ADMIN_GRANTED, user.getId(), previous.name(), Role.ADMIN.name(),
                AdminAudit.BOOTSTRAP_REASON);
        events.publish(user, EventTypes.USER_UPDATED);
        log.info("Granted ADMIN to user {} (was {}) from the configured admin list", user.getId(), previous);
    }

    private void demote(User user, AdminAudit.Entry grant) {
        Role restored = roleBefore(grant);
        user.setRole(restored);
        entityManager.flush();
        audit.recordSystem(AdminAudit.ADMIN_REVOKED, user.getId(), Role.ADMIN.name(), restored.name(),
                AdminAudit.BOOTSTRAP_REASON);
        events.publish(user, EventTypes.USER_UPDATED);
        log.info("Revoked ADMIN from user {} (now {}): no longer on the configured admin list", user.getId(),
                restored);
    }

    /** The role recorded when ADMIN was granted; the least privileged one if that is unusable. */
    private static Role roleBefore(AdminAudit.Entry grant) {
        try {
            Role role = Role.valueOf(grant.previousValue());
            return role == Role.ADMIN ? Role.SEEKER : role;
        } catch (IllegalArgumentException | NullPointerException ex) {
            return Role.SEEKER;
        }
    }
}
