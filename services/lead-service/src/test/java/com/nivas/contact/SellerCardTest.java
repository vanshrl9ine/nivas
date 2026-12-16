package com.nivas.contact;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.contracts.identity.Role;
import com.nivas.users.UserContacts.UserContact;

class SellerCardTest {

    @Test
    void namesAreShortenedToFirstNameAndInitial() {
        assertThat(SellerCard.displayName(seller("Priya Sharma", Role.OWNER, null), "OWNER")).isEqualTo("Priya S.");
        assertThat(SellerCard.displayName(seller("  priya  kumari sharma ", Role.OWNER, null), "OWNER"))
                .isEqualTo("priya S.");
        assertThat(SellerCard.displayName(seller("Priya", Role.OWNER, null), "OWNER")).isEqualTo("Priya");
        assertThat(SellerCard.displayName(seller(null, Role.OWNER, null), "OWNER")).isEqualTo("Seller");
        assertThat(SellerCard.displayName(seller("Kiran Mehta", Role.AGENT, "Mehta Realty"), "AGENT"))
                .isEqualTo("Mehta Realty");
        // An agency name only shows for an agent listing.
        assertThat(SellerCard.displayName(seller("Kiran Mehta", Role.AGENT, "Mehta Realty"), "OWNER"))
                .isEqualTo("Kiran M.");
    }

    @Test
    void theListingsSellerTypeWinsOverTheRole() {
        assertThat(SellerCard.type("OWNER", seller("A", Role.AGENT, null))).isEqualTo("OWNER");
        assertThat(SellerCard.type(null, seller("A", Role.AGENT, null))).isEqualTo("AGENT");
        assertThat(SellerCard.type(null, seller("A", Role.ADMIN, null))).isEqualTo("OWNER");
        assertThat(SellerCard.type(" ", seller("A", null, null))).isEqualTo("OWNER");
    }

    @Test
    void numbersAreSpelledThreeWays() {
        for (String raw : new String[] { "+919876543210", "9876543210", "09876543210", "+91 98765-43210" }) {
            String e164 = SellerCard.e164(raw);
            assertThat(e164).as(raw).isEqualTo("+919876543210");
            assertThat(SellerCard.display(e164)).isEqualTo("+91 98765 43210");
            assertThat(SellerCard.whatsappUrl(e164)).isEqualTo("https://wa.me/919876543210");
        }
        assertThat(SellerCard.display(SellerCard.e164("+14155550100"))).isEqualTo("+14155550100");
    }

    @Test
    void theContactRecordNeverPrintsItsNumberOrEmail() {
        UserContact contact = new UserContact(UUID.randomUUID(), "Priya Sharma", "priya@example.test",
                "+919876543210", true, Role.OWNER, null, true);
        assertThat(contact.toString()).doesNotContain("9876543210").doesNotContain("priya@");
    }

    private static UserContact seller(String name, Role role, String agency) {
        return new UserContact(UUID.randomUUID(), name, null, "+919876543210", true, role, agency, true);
    }
}
