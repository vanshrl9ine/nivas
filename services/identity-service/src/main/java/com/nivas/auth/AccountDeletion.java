package com.nivas.auth;

import java.time.Clock;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.admin.AdminAudit;
import com.nivas.auth.domain.User;

/**
 * Self-service account deletion (F-31), in one transaction: the account is
 * anonymised and published by {@link AuthService#deleteAccount}, any reset
 * link or code still pending dies with it, and the audit records that it
 * happened (by id only, so the row keeps nothing the deletion removed).
 */
@Service
public class AccountDeletion {

    private final AuthService authService;
    private final PasswordResetTokens resetTokens;
    private final AdminAudit audit;
    private final Clock clock;

    public AccountDeletion(AuthService authService, PasswordResetTokens resetTokens, AdminAudit audit, Clock clock) {
        this.authService = authService;
        this.resetTokens = resetTokens;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public void delete(UUID userId, String currentPassword) {
        User deleted = authService.deleteAccount(userId, currentPassword, clock.instant());
        resetTokens.spendAll(userId, deleted.getDeletedAt());
        audit.recordSystem(AdminAudit.ACCOUNT_DELETED, userId, "ENABLED", "DELETED", AdminAudit.OWNER_REQUEST);
    }
}
