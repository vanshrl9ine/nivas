package com.nivas.profile;

import java.time.Duration;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.auth.dto.AuthDtos.UserResponse;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.profile.ProfileDtos.EmailRequest;
import com.nivas.profile.ProfileDtos.EmailVerified;
import com.nivas.profile.ProfileDtos.EmailVerifyRequest;
import com.nivas.profile.ProfileDtos.PasswordChange;
import com.nivas.profile.ProfileDtos.ProfileUpdate;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/** The account page (BE3-16, F-31, §3.7). */
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Account", description = "Profile, email and password of the signed-in account")
public class ProfileController {

    /** Confirmation links one account may ask for in an hour. */
    static final int EMAIL_REQUEST_LIMIT = 5;
    /** Link confirmations per address in an hour; each link is 256 random bits, so this only slows scanning. */
    static final int EMAIL_VERIFY_LIMIT = 30;
    /** Password changes per account in an hour: each wrong current password is a guess at it. */
    static final int PASSWORD_CHANGE_LIMIT = 10;

    private final AccountService accounts;
    private final RateLimiter rateLimiter;

    public ProfileController(AccountService accounts, RateLimiter rateLimiter) {
        this.accounts = accounts;
        this.rateLimiter = rateLimiter;
    }

    @PatchMapping("/me/profile")
    @Operation(summary = "Change name, seller type and agent profile")
    public UserResponse updateProfile(@CurrentUser AppUserPrincipal principal,
            @Valid @RequestBody ProfileUpdate request) {
        return accounts.updateProfile(principal.getId(), request);
    }

    @PostMapping("/me/email")
    @Operation(summary = "Send a confirmation link to a new email address")
    public ResponseEntity<Void> requestEmail(@CurrentUser AppUserPrincipal principal,
            @Valid @RequestBody EmailRequest request) {
        rateLimiter.consume("email-change", "u:" + principal.getId(), EMAIL_REQUEST_LIMIT, Duration.ofHours(1));
        accounts.requestEmail(principal.getId(), request.email());
        return ResponseEntity.accepted().build();
    }

    /** Public: the token is the credential. A GET never gets here; the web page POSTs after a click (DEC-16). */
    @PostMapping("/email/verify")
    @Operation(summary = "Confirm an email address with the link token")
    public EmailVerified verifyEmail(@Valid @RequestBody EmailVerifyRequest request, HttpServletRequest http) {
        rateLimiter.consume("email-verify", RateLimitSubject.of(null, http), EMAIL_VERIFY_LIMIT,
                Duration.ofHours(1));
        return new EmailVerified(accounts.verifyEmail(request.token()), true);
    }

    @PostMapping("/me/password")
    @Operation(summary = "Set or change the password (re-authentication required)")
    public ResponseEntity<Void> changePassword(@CurrentUser AppUserPrincipal principal,
            @Valid @RequestBody PasswordChange request) {
        rateLimiter.consume("password-change", "u:" + principal.getId(), PASSWORD_CHANGE_LIMIT, Duration.ofHours(1));
        accounts.changePassword(principal.getId(), request.currentPassword(), request.newPassword(),
                request.refreshToken());
        return ResponseEntity.noContent().build();
    }
}
