package com.nivas.seller;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import com.nivas.catalog.ReraIds;
import com.nivas.contracts.listing.SellerType;

/**
 * The seller as a public listing page shows them (§3.2): a short name, OWNER or
 * AGENT, whether their phone is verified, and an agent's agency and RERA
 * registration. Never an id, a full name, a phone number or an email: the
 * name is free text from the seller, so any word of it with a digit or an '@'
 * is left out, and an agent's RERA number is shown only when it has the shape
 * of one ({@link ReraIds}).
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
                agent && ReraIds.isValid(profile.getAgentReraNumber()) ? profile.getAgentReraNumber() : null,
                agent ? profile.getAgentReraState() : null);
    }

    /**
     * "Priya Sharma" → "Priya S."; one name stays as it is; nothing → "Owner" or
     * "Agent". Words with a digit or an '@' are dropped first, so a phone number
     * or an email typed as a name never shows: "9876543210 Sharma" → "Sharma",
     * "priya@gmail.com" → "Owner".
     */
    public static String displayName(String fullName, SellerType type) {
        String fallback = type == SellerType.AGENT ? "Agent" : "Owner";
        if (fullName == null || fullName.isBlank()) {
            return fallback;
        }
        List<String> parts = Arrays.stream(fullName.trim().split("\\s+"))
                .filter(SellerSummary::isPublishable)
                .toList();
        if (parts.isEmpty()) {
            return fallback;
        }
        if (parts.size() == 1) {
            return parts.getFirst();
        }
        String last = parts.getLast();
        return parts.getFirst() + " " + last.substring(0, 1).toUpperCase(Locale.ROOT) + ".";
    }

    private static boolean isPublishable(String word) {
        return word.chars().noneMatch(c -> c == '@' || Character.isDigit(c));
    }
}
