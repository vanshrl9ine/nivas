package com.nivas.contact;

import java.util.Locale;

import com.nivas.contracts.identity.Role;
import com.nivas.users.UserContacts.UserContact;

/** How a seller is shown on the reveal card: a short name, a type, and the number in three spellings. */
public final class SellerCard {

    static final String DEFAULT_NAME = "Seller";

    private SellerCard() {
    }

    /** "Priya Sharma" → "Priya S."; an agent with an agency shows the agency. */
    static String displayName(UserContact seller, String type) {
        if ("AGENT".equals(type) && seller.agencyName() != null && !seller.agencyName().isBlank()) {
            return seller.agencyName().strip();
        }
        String name = seller.fullName() == null ? "" : seller.fullName().strip();
        if (name.isEmpty()) {
            return DEFAULT_NAME;
        }
        String[] parts = name.split("\\s+");
        if (parts.length == 1) {
            return parts[0];
        }
        String last = parts[parts.length - 1];
        return parts[0] + " " + last.substring(0, 1).toUpperCase(Locale.ROOT) + ".";
    }

    /** The listing's published seller type, else the account's role. */
    static String type(String listingSellerType, UserContact seller) {
        if (listingSellerType != null && !listingSellerType.isBlank()) {
            return listingSellerType;
        }
        return seller.role() == Role.AGENT ? "AGENT" : "OWNER";
    }

    /** {@code +} and digits; a bare ten-digit number is taken as Indian. */
    public static String e164(String phone) {
        String digits = phone.replaceAll("[^0-9]", "");
        if (digits.length() == 10) {
            digits = "91" + digits;
        } else if (digits.length() == 11 && digits.startsWith("0")) {
            digits = "91" + digits.substring(1);
        }
        return "+" + digits;
    }

    /** "+91 98765 43210" for Indian numbers, the E.164 form otherwise. */
    static String display(String e164) {
        if (e164.matches("\\+91[0-9]{10}")) {
            return "+91 " + e164.substring(3, 8) + " " + e164.substring(8);
        }
        return e164;
    }

    static String whatsappUrl(String e164) {
        return "https://wa.me/" + e164.substring(1);
    }
}
