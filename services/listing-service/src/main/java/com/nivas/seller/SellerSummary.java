package com.nivas.seller;

import java.util.Locale;

import com.nivas.contracts.listing.SellerType;

/**
 * The seller as a public listing page shows them (§3.2): a short name, OWNER or
 * AGENT, whether their phone is verified, and an agent's agency and RERA
 * registration. Never an id, a full name, a phone number or an email.
 */
public record SellerSummary(String displayName, SellerType type, boolean phoneVerified, String agencyName,
        String reraNumber, String reraState) {

    /** @param profile the replica; null before the seller's first user event arrives */
    public static SellerSummary of(SellerProfile profile) {
        if (profile == null) {
            return new SellerSummary("Owner", SellerType.OWNER, false, null, null, null);
        }
        SellerType type = profile.getSellerType();
        boolean agent = type == SellerType.AGENT;
        return new SellerSummary(displayName(profile.getFullName(), type), type, profile.isPhoneVerified(),
                agent ? profile.getAgencyName() : null,
                agent ? profile.getAgentReraNumber() : null,
                agent ? profile.getAgentReraState() : null);
    }

    /** "Priya Sharma" → "Priya S."; one name stays as it is; nothing → "Owner" or "Agent". */
    public static String displayName(String fullName, SellerType type) {
        String fallback = type == SellerType.AGENT ? "Agent" : "Owner";
        if (fullName == null || fullName.isBlank()) {
            return fallback;
        }
        String[] parts = fullName.trim().split("\\s+");
        if (parts.length == 1) {
            return parts[0];
        }
        String last = parts[parts.length - 1];
        return parts[0] + " " + last.substring(0, 1).toUpperCase(Locale.ROOT) + ".";
    }
}
