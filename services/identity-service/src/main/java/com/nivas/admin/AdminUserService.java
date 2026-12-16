package com.nivas.admin;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.auth.RefreshTokenStore;
import com.nivas.auth.UserEvents;
import com.nivas.auth.UserRepository;
import com.nivas.auth.domain.User;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.contracts.events.EventTypes;

/**
 * What an admin can do to another account (§3.7). Every change writes its
 * audit row and its {@code user.updated} event in the same transaction as the
 * change itself.
 */
@Service
public class AdminUserService {

    private static final Logger log = LoggerFactory.getLogger(AdminUserService.class);

    /** An admin may not lock themselves out; another admin can. */
    public static class SelfAction extends ApiException {
        public SelfAction() {
            super(HttpStatus.CONFLICT, "cannot_change_self", "You can't do this to your own account");
        }
    }

    private final UserRepository users;
    private final AdminAudit audit;
    private final UserEvents events;
    private final RefreshTokenStore refreshTokens;

    public AdminUserService(UserRepository users, AdminAudit audit, UserEvents events,
            RefreshTokenStore refreshTokens) {
        this.users = users;
        this.audit = audit;
        this.events = events;
        this.refreshTokens = refreshTokens;
    }

    /**
     * Disables the account: sign-in and refresh fail from now on, every session
     * is revoked, and {@code user.updated} goes out with {@code enabled=false}
     * and no contact details (listing-service archives the listings, BE1-19).
     * Deactivating an account that is already disabled changes and audits nothing.
     */
    @Transactional
    public void deactivate(UUID adminId, UUID targetId, String reason) {
        if (adminId.equals(targetId)) {
            throw new SelfAction();
        }
        User user = users.findById(targetId).orElseThrow(() -> new NotFoundException("No such account"));
        if (!user.isEnabled()) {
            return;
        }
        user.setEnabled(false);
        User saved = users.saveAndFlush(user);
        audit.recordAdmin(adminId, AdminAudit.ACCOUNT_DEACTIVATED, targetId, "ENABLED", "DISABLED", clean(reason));
        events.publish(saved, EventTypes.USER_UPDATED);
        refreshTokens.revokeAll(targetId);
        log.info("Admin {} deactivated user {}", adminId, targetId);
    }

    static String clean(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String flat = reason.replaceAll("\\s+", " ").strip();
        return flat.length() <= 500 ? flat : flat.substring(0, 500);
    }
}
