package com.nivas.auth;

import java.time.Duration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

import com.nivas.auth.dto.AuthDtos.DeleteAccountRequest;
import com.nivas.auth.dto.AuthDtos.ForgotPasswordRequest;
import com.nivas.auth.dto.AuthDtos.OtpRequest;
import com.nivas.auth.dto.AuthDtos.PhoneRequest;
import com.nivas.auth.dto.AuthDtos.PhoneVerifyRequest;
import com.nivas.auth.dto.AuthDtos.ResetPasswordRequest;
import com.nivas.auth.dto.AuthDtos.OtpRequestedResponse;
import com.nivas.auth.dto.AuthDtos.OtpVerifyRequest;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.auth.dto.AuthDtos.LoginRequest;
import com.nivas.auth.dto.AuthDtos.RefreshRequest;
import com.nivas.auth.dto.AuthDtos.RegisterRequest;
import com.nivas.auth.dto.AuthDtos.TokenResponse;
import com.nivas.auth.dto.AuthDtos.UserResponse;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Authentication", description = "Registration, login and token lifecycle")
public class AuthController {

    /** Forgot-password requests per address and per IP (backlog §3.7). */
    static final int FORGOT_LIMIT = 5;
    /** Reset attempts per IP: each code already dies after 5 wrong guesses; this slows scanning across accounts. */
    static final int RESET_LIMIT = 30;
    /** Phone verification codes one account may ask for, across all numbers. */
    static final int PHONE_REQUEST_LIMIT = 10;

    /** Deletion attempts per account: each wrong password is a guess at it. */
    static final int DELETE_LIMIT = 10;

    private final AuthService authService;
    private final PasswordResetService passwordResetService;
    private final AccountDeletion accountDeletion;
    private final RateLimiter rateLimiter;
    private final LoginThrottle loginThrottle;

    public AuthController(AuthService authService, PasswordResetService passwordResetService,
            AccountDeletion accountDeletion, RateLimiter rateLimiter, LoginThrottle loginThrottle) {
        this.authService = authService;
        this.passwordResetService = passwordResetService;
        this.accountDeletion = accountDeletion;
        this.rateLimiter = rateLimiter;
        this.loginThrottle = loginThrottle;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create an account and receive a token pair")
    public TokenResponse register(@Valid @RequestBody RegisterRequest request, HttpServletRequest http) {
        // BE3-06 (§3.7): 20 accounts an hour per address. Requests from the
        // website's own servers are exempt here (see RateLimiter).
        rateLimiter.consume("register-ip", RateLimitSubject.of(null, http),
                loginThrottle.properties().registrationsPerIp(), Duration.ofHours(1));
        return authService.register(request);
    }

    @PostMapping("/login")
    @Operation(summary = "Exchange credentials for a token pair")
    public TokenResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        // BE3-06 (§3.7): once an email or an address has used up its failed
        // sign-ins, even the right password waits for the window to pass.
        String ip = RateLimitSubject.of(null, http);
        loginThrottle.check(request.email(), ip);
        try {
            return authService.login(request);
        } catch (BadCredentialsException ex) {
            loginThrottle.failed(request.email(), ip);
            throw ex;
        }
    }

    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Send a one-time sign-in code to a mobile number")
    public OtpRequestedResponse requestOtp(@Valid @RequestBody OtpRequest request, HttpServletRequest http) {
        // Per-IP on top of otp-service's per-number limits: stops one client
        // spraying codes at many numbers, which per-number limits cannot see.
        rateLimiter.consume("otp-request", RateLimitSubject.clientIp(http), 10, Duration.ofHours(1));
        return authService.requestOtp(request.phone(), request.channel());
    }

    @PostMapping("/otp/verify")
    @Operation(summary = "Sign in (or sign up) with the code sent to a mobile number")
    public TokenResponse verifyOtp(@Valid @RequestBody OtpVerifyRequest request, HttpServletRequest http) {
        rateLimiter.consume("otp-verify", RateLimitSubject.clientIp(http), 30, Duration.ofHours(1));
        return authService.verifyOtp(request);
    }

    @PostMapping("/refresh")
    @Operation(summary = "Exchange a refresh token for a new pair (the old one is revoked)")
    public TokenResponse refresh(@Valid @RequestBody RefreshRequest request) {
        return authService.refresh(request.refreshToken());
    }

    @PostMapping("/logout")
    @Operation(summary = "Revoke a single refresh token")
    public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest request) {
        authService.logout(request.refreshToken());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/logout-all")
    @Operation(summary = "Revoke every refresh token belonging to the caller")
    public ResponseEntity<Void> logoutEverywhere(@CurrentUser AppUserPrincipal principal) {
        authService.logoutEverywhere(principal.getId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/password/forgot")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Send a reset link (email) or code (SMS); never says whether an account matched")
    public Map<String, Object> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request,
            HttpServletRequest http) {
        String address = PasswordResetService.addressOf(request);
        rateLimiter.consume("password-forgot-ip", RateLimitSubject.clientIp(http), FORGOT_LIMIT, Duration.ofHours(1));
        // Keyed by a hash: the limiter's keys are not a place for addresses.
        rateLimiter.consume("password-forgot-address", sha256(address), FORGOT_LIMIT, Duration.ofHours(1));
        passwordResetService.forgot(request);
        return Map.of();
    }

    @PostMapping("/password/reset")
    @Operation(summary = "Set a new password with the emailed link token or the texted code; signs out every session")
    public ResponseEntity<Void> resetPassword(@Valid @RequestBody ResetPasswordRequest request,
            HttpServletRequest http) {
        rateLimiter.consume("password-reset-ip", RateLimitSubject.clientIp(http), RESET_LIMIT, Duration.ofHours(1));
        passwordResetService.reset(request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/me/phone/request")
    @Operation(summary = "Text a code to confirm a number for the signed-in account")
    public ResponseEntity<Void> requestPhoneVerification(@CurrentUser AppUserPrincipal principal,
            @Valid @RequestBody PhoneRequest request) {
        rateLimiter.consume("phone-verify-request", "u:" + principal.getId(), PHONE_REQUEST_LIMIT,
                Duration.ofHours(1));
        authService.requestPhoneVerification(principal.getId(), request.phone());
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/me/phone/verify")
    @Operation(summary = "Confirm the number with the texted code; it becomes the account's verified phone")
    public UserResponse verifyPhone(@CurrentUser AppUserPrincipal principal,
            @Valid @RequestBody PhoneVerifyRequest request) {
        return authService.verifyPhone(principal.getId(), request);
    }

    @GetMapping("/me")
    @Operation(summary = "Return the currently authenticated user")
    public UserResponse me(@CurrentUser AppUserPrincipal principal) {
        return authService.currentUser(principal.getId());
    }

    @DeleteMapping("/me")
    @Operation(summary = "Delete the signed-in account after re-authentication; it is anonymised and signed out everywhere")
    public ResponseEntity<Void> deleteMe(@CurrentUser AppUserPrincipal principal,
            @Valid @RequestBody DeleteAccountRequest request) {
        rateLimiter.consume("account-delete", "u:" + principal.getId(), DELETE_LIMIT, Duration.ofHours(1));
        accountDeletion.delete(principal.getId(), request.currentPassword());
        return ResponseEntity.noContent().build();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
