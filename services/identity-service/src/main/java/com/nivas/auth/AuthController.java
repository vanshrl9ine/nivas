package com.nivas.auth;

import java.time.Duration;

import com.nivas.auth.dto.AuthDtos.OtpRequest;
import com.nivas.auth.dto.AuthDtos.OtpRequestedResponse;
import com.nivas.auth.dto.AuthDtos.OtpVerifyRequest;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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

    private final AuthService authService;
    private final RateLimiter rateLimiter;

    public AuthController(AuthService authService, RateLimiter rateLimiter) {
        this.authService = authService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create an account and receive a token pair")
    public TokenResponse register(@Valid @RequestBody RegisterRequest request) {
        return authService.register(request);
    }

    @PostMapping("/login")
    @Operation(summary = "Exchange credentials for a token pair")
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    @PostMapping("/otp/request")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Send a one-time sign-in code to a mobile number")
    public OtpRequestedResponse requestOtp(@Valid @RequestBody OtpRequest request, HttpServletRequest http) {
        // Per-IP on top of otp-service's per-number limits: stops one client
        // spraying codes at many numbers, which per-number limits cannot see.
        rateLimiter.consume("otp-request", RateLimitSubject.clientIp(http), 10, Duration.ofHours(1));
        return authService.requestOtp(request.phone());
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

    @GetMapping("/me")
    @Operation(summary = "Return the currently authenticated user")
    public UserResponse me(@CurrentUser AppUserPrincipal principal) {
        return authService.currentUser(principal.getId());
    }
}
