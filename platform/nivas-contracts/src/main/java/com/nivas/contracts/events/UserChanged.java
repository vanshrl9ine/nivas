package com.nivas.contracts.events;

import java.util.UUID;

import com.nivas.contracts.identity.Role;

/**
 * An account as other services may see it.
 *
 * <p>No credentials, ever. The phone number is included because sellers' contact
 * details are delivered to buyers by notification-service, which must not have to
 * call identity-service to send a message.
 *
 * <p>Round-2 fields (nullable or defaulted, so events from an older producer
 * still parse):
 *
 * @param enabled         false once the account is deactivated or deleted;
 *                        listing-service closes the seller's listings on it
 * @param emailVerified   whether the email address has been confirmed; false
 *                        when the producer predates the field
 * @param agencyName      an agent's agency, shown on their listings; null for
 *                        owners and seekers
 * @param agentReraNumber an agent's own RERA registration number; never put in
 *                        structured data
 * @param agentReraState  the state that issued {@code agentReraNumber}
 */
public record UserChanged(
        UUID userId,
        String email,
        String fullName,
        String phone,
        boolean phoneVerified,
        Role role,
        boolean enabled,
        boolean emailVerified,
        String agencyName,
        String agentReraNumber,
        String agentReraState) {

    /**
     * The pre-round-2 shape, kept so producers and tests written before the new
     * fields compile unchanged: email not known to be verified, no agent fields.
     *
     * @deprecated use the canonical constructor and fill the round-2 fields.
     */
    @Deprecated
    public UserChanged(
            UUID userId,
            String email,
            String fullName,
            String phone,
            boolean phoneVerified,
            Role role,
            boolean enabled) {
        this(userId, email, fullName, phone, phoneVerified, role, enabled, false, null, null, null);
    }
}
