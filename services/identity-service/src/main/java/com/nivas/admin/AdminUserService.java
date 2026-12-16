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
import com.nivas.contracts.identity.Role;
import com.nivas.contracts.listing.SellerType;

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

    /** Only owners and agents have a seller type to correct. */
    public static class NotASeller extends ApiException {
        public NotASeller() {
            super(HttpStatus.CONFLICT, "not_a_seller", "Only owner and agent accounts have a seller type");
        }
    }

    /** The account's id, role and the seller type buyers now see. */
    public record SellerTypeResult(UUID id, Role role, SellerType sellerType) {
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

    /**
     * F-25 "agent posing as owner" (and back): the seller type buyers see is
     * derived from the role, so this sets the role to AGENT or OWNER, audits
     * it with the reason, and publishes {@code user.updated} so listing-service
     * relabels that seller's listings. Setting the type it already has changes
     * and audits nothing.
     */
    @Transactional
    public SellerTypeResult relabel(UUID adminId, UUID targetId, SellerType sellerType, String reason) {
        if (adminId.equals(targetId)) {
            throw new SelfAction();
        }
        User user = users.findById(targetId).orElseThrow(() -> new NotFoundException("No such account"));
        if (user.getRole() != Role.OWNER && user.getRole() != Role.AGENT) {
            throw new NotASeller();
        }
        Role target = sellerType == SellerType.AGENT ? Role.AGENT : Role.OWNER;
        if (user.getRole() != target) {
            Role previous = user.getRole();
            user.setRole(target);
            User saved = users.saveAndFlush(user);
            audit.recordAdmin(adminId, AdminAudit.SELLER_TYPE_CHANGED, targetId, previous.name(), target.name(),
                    clean(reason));
            events.publish(saved, EventTypes.USER_UPDATED);
            log.info("Admin {} relabelled user {} from {} to {}", adminId, targetId, previous, target);
        }
        return new SellerTypeResult(user.getId(), user.getRole(), sellerType);
    }

    static String clean(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String flat = reason.replaceAll("\\s+", " ").strip();
        return flat.length() <= 500 ? flat : flat.substring(0, 500);
    }
}
