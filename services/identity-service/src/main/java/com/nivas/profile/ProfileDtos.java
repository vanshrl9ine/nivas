package com.nivas.profile;

import com.nivas.contracts.identity.Role;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Request shapes for the account page (BE3-16, §3.7). */
public final class ProfileDtos {

    private ProfileDtos() {
    }

    /** Every field optional; an empty string clears an agent field. */
    public record ProfileUpdate(
            @Size(max = 120) String fullName,
            Role sellerType,
            @Size(max = 120) String agencyName,
            @Size(max = 100) String agentReraNumber,
            @Size(max = 40) String agentReraState) {
    }

    public record EmailRequest(@NotBlank @Email @Size(max = 254) String email) {
    }

    public record EmailVerifyRequest(@NotBlank @Size(max = 200) String token) {
    }

    /**
     * {@code currentPassword} is required when the account has a password.
     * {@code refreshToken} (optional) names the caller's own session, which stays
     * signed in; every other session is signed out.
     */
    public record PasswordChange(
            @Size(max = 200) String currentPassword,
            String newPassword,
            @Size(max = 4096) String refreshToken) {
    }

    public record EmailVerified(String email, boolean emailVerified) {
    }
}
