package com.nivas.auth.dto;

import java.time.Instant;
import java.util.UUID;

import com.nivas.contracts.identity.Role;
import com.nivas.auth.domain.User;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Request and response shapes for the auth endpoints. */
public final class AuthDtos {

    private AuthDtos() {
    }

    public record RegisterRequest(
            @NotBlank @Email @Size(max = 254) String email,

            // 12 rather than the customary 8: this is the only credential in the
            // system and length dominates every other password rule.
            // 72 is BCrypt's limit (in bytes; AuthService also checks the byte length).
            @NotBlank @Size(min = 12, max = 72,
                    message = "Password must be between 12 and 72 characters") String password,

            @NotBlank @Size(max = 120) String fullName,

            @Pattern(regexp = "^$|^\\+?[0-9]{7,15}$",
                    message = "Phone must be 7-15 digits, optionally starting with +") String phone,

            /** Optional; anything other than OWNER or AGENT is treated as SEEKER. */
            Role role) {
    }

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    public record TokenResponse(
            String accessToken,
            String refreshToken,
            String tokenType,
            long expiresInSeconds,
            UserResponse user) {

        public static TokenResponse of(String accessToken, String refreshToken, long expiresInSeconds,
                UserResponse user) {
            return new TokenResponse(accessToken, refreshToken, "Bearer", expiresInSeconds, user);
        }
    }

    public record UserResponse(
            UUID id,
            String email,
            String fullName,
            String phone,
            Role role,
            boolean emailVerified,
            boolean phoneVerified,
            Instant createdAt,
            // BE3-16 (§3.7): whether a password is set; OWNER/AGENT for sellers (null otherwise); agent profile.
            boolean hasPassword,
            String sellerType,
            String agencyName,
            String agentReraNumber,
            String agentReraState) {

        public static UserResponse from(User user) {
            String sellerType = switch (user.getRole()) {
                case OWNER, AGENT -> user.getRole().name();
                default -> null;
            };
            return new UserResponse(user.getId(), user.getEmail(), user.getFullName(), user.getPhone(),
                    user.getRole(), user.isEmailVerified(), user.isPhoneVerified(), user.getCreatedAt(),
                    user.hasPassword(), sellerType, user.getAgencyName(), user.getAgentReraNumber(),
                    user.getAgentReraState());
        }
    }

    /**
     * Indian numbers may be sent as 10 digits; anything else needs its country code.
     * {@code channel}: SMS (the default) or WHATSAPP (BE3-20; 400 channel_unavailable while it is off).
     */
    public record OtpRequest(
            @NotBlank @Pattern(regexp = "^\\+?[0-9 ]{10,18}$", message = "Enter a valid mobile number") String phone,
            @Pattern(regexp = "^(?i)(SMS|WHATSAPP)$", message = "The channel is SMS or WHATSAPP") String channel) {

        public OtpRequest(String phone) {
            this(phone, null);
        }
    }

    public record OtpVerifyRequest(
            @NotBlank @Pattern(regexp = "^\\+?[0-9 ]{10,18}$", message = "Enter a valid mobile number") String phone,
            @NotBlank @Pattern(regexp = "^[0-9]{6}$", message = "The code is 6 digits") String code,
            /* Used only when this sign-in creates the account. */
            @Size(max = 120) String fullName,
            Role role) {
    }

    /**
     * Exactly one of {@code email} or {@code phone}. The answer is the same
     * whether or not an account matches.
     */
    public record ForgotPasswordRequest(
            @Email @Size(max = 254) String email,
            @Pattern(regexp = "^\\+?[0-9 ]{10,18}$", message = "Enter a valid mobile number") String phone) {
    }

    /**
     * Either {@code token} (from the emailed link) or {@code phone} and
     * {@code code} (from the text message), plus the new password, which follows
     * the registration rules.
     */
    public record ResetPasswordRequest(
            @Size(max = 200) String token,
            @Pattern(regexp = "^\\+?[0-9 ]{10,18}$", message = "Enter a valid mobile number") String phone,
            @Pattern(regexp = "^[0-9]{6}$", message = "The code is 6 digits") String code,
            @NotBlank @Size(min = 12, max = 72,
                    message = "Password must be between 12 and 72 characters") String newPassword) {
    }

    /** A number the signed-in user wants to confirm as theirs. */
    public record PhoneRequest(
            @NotBlank @Pattern(regexp = "^\\+?[0-9 ]{10,18}$", message = "Enter a valid mobile number") String phone) {
    }

    public record PhoneVerifyRequest(
            @NotBlank @Pattern(regexp = "^\\+?[0-9 ]{10,18}$", message = "Enter a valid mobile number") String phone,
            @NotBlank @Pattern(regexp = "^[0-9]{6}$", message = "The code is 6 digits") String code) {
    }

    /**
     * {@code confirm} must be exactly "DELETE" (the typed confirmation).
     * {@code currentPassword} is the re-authentication for accounts with a
     * password; phone-only accounts leave it out and must have verified a code
     * in the last 10 minutes.
     */
    public record DeleteAccountRequest(
            @NotBlank @Pattern(regexp = "^DELETE$", message = "Type DELETE to confirm") String confirm,
            @Size(max = 200) String currentPassword) {
    }

    /**
     * The same body whether or not the number has an account, so the endpoint
     * cannot be used to find out who is registered.
     */
    public record OtpRequestedResponse(String phone, long resendAfterSeconds, long expiresInSeconds) {
    }
}
