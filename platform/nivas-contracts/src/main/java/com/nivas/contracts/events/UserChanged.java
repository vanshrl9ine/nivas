package com.nivas.contracts.events;

import java.util.UUID;

import com.nivas.contracts.identity.Role;

/**
 * An account as other services may see it.
 *
 * <p>No credentials, ever. The phone number is included because sellers' contact
 * details are delivered to buyers by notification-service, which must not have to
 * call identity-service to send a message.
 */
public record UserChanged(
        UUID userId,
        String email,
        String fullName,
        String phone,
        boolean phoneVerified,
        Role role,
        boolean enabled) {
}
