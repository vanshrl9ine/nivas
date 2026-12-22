package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nivas.contracts.listing.SellerType;
import com.nivas.seller.SellerProfile;

/** The seller type buyers see follows the replicated role, except that ADMIN never shows. */
class SellerTypeTest {

    @Test
    @DisplayName("AGENT is an agent; OWNER and SEEKER sell as owners")
    void fromRole() {
        assertThat(profile("AGENT").getSellerType()).isEqualTo(SellerType.AGENT);
        assertThat(profile("OWNER").getSellerType()).isEqualTo(SellerType.OWNER);
        assertThat(profile("SEEKER").getSellerType()).isEqualTo(SellerType.OWNER);
    }

    @Test
    @DisplayName("promotion to ADMIN keeps the previous seller type; a first-seen ADMIN is an owner")
    void adminKeepsThePrevious() {
        SellerProfile agent = profile("AGENT");
        agent.apply("Asha", null, "ADMIN", 2);
        assertThat(agent.getSellerType()).isEqualTo(SellerType.AGENT);

        agent.apply("Asha", null, "AGENT", 3);
        assertThat(agent.getSellerType()).isEqualTo(SellerType.AGENT);

        assertThat(profile("ADMIN").getSellerType()).isEqualTo(SellerType.OWNER);
    }

    @Test
    @DisplayName("enabled follows events both ways, never an older one; the same version again applies (a republish)")
    void enabledFollowsTheNewestEvent() {
        SellerProfile seller = profile("OWNER");
        assertThat(seller.isEnabled()).isTrue();
        assertThat(seller.apply("Asha", null, "OWNER", 3, false, null, null, null, false)).isTrue();
        assertThat(seller.isEnabled()).isFalse();
        assertThat(seller.apply("Asha", null, "OWNER", 2, false, null, null, null, true)).isFalse();
        assertThat(seller.isEnabled()).isFalse();
        assertThat(seller.apply("Asha", null, "OWNER", 4, false, null, null, null, true)).isTrue();
        assertThat(seller.isEnabled()).isTrue();
        assertThat(seller.apply("Asha", null, "OWNER", 4, false, null, null, null, false)).isTrue();
        assertThat(seller.isEnabled()).isFalse();
    }

    private static SellerProfile profile(String role) {
        SellerProfile profile = new SellerProfile(UUID.randomUUID());
        profile.apply("Asha", null, role, 1);
        return profile;
    }

    @Test
    @DisplayName("the public seller block: short name, agency details for agents only")
    void summary() {
        SellerProfile owner = new SellerProfile(UUID.randomUUID());
        owner.apply("Priya  Sharma ", "+919800000000", "OWNER", 1, true, "Ignored Agency", "X", "Y", true);
        com.nivas.seller.SellerSummary ownerView = com.nivas.seller.SellerSummary.of(owner);
        assertThat(ownerView.displayName()).isEqualTo("Priya S.");
        assertThat(ownerView.phoneVerified()).isTrue();
        assertThat(ownerView.agencyName()).isNull();
        assertThat(ownerView.reraNumber()).isNull();

        SellerProfile agent = new SellerProfile(UUID.randomUUID());
        agent.apply("ravi kumar", null, "AGENT", 1, false, "Southside Homes", "PRM/1", "Karnataka", true);
        com.nivas.seller.SellerSummary agentView = com.nivas.seller.SellerSummary.of(agent);
        assertThat(agentView.displayName()).isEqualTo("ravi K.");
        assertThat(agentView.type()).isEqualTo(SellerType.AGENT);
        assertThat(agentView.agencyName()).isEqualTo("Southside Homes");
        assertThat(agentView.reraState()).isEqualTo("Karnataka");

        SellerProfile single = new SellerProfile(UUID.randomUUID());
        single.apply("Madonna", null, "OWNER", 1);
        assertThat(com.nivas.seller.SellerSummary.of(single).displayName()).isEqualTo("Madonna");
        SellerProfile nameless = new SellerProfile(UUID.randomUUID());
        nameless.apply(" ", null, "AGENT", 1);
        assertThat(com.nivas.seller.SellerSummary.of(nameless).displayName()).isEqualTo("Agent");
        assertThat(com.nivas.seller.SellerSummary.of(null).displayName()).isEqualTo("Owner");
    }

    @Test
    @DisplayName("a phone number or an email typed as a name is never published")
    void contactDetailsInTheNameAreDropped() {
        assertThat(com.nivas.seller.SellerSummary.displayName("9876543210 Sharma", SellerType.OWNER))
                .isEqualTo("Sharma");
        assertThat(com.nivas.seller.SellerSummary.displayName("9876543210", SellerType.OWNER)).isEqualTo("Owner");
        assertThat(com.nivas.seller.SellerSummary.displayName("priya@gmail.com", SellerType.AGENT))
                .isEqualTo("Agent");
        assertThat(com.nivas.seller.SellerSummary.displayName("Priya 98765 43210 Sharma", SellerType.OWNER))
                .isEqualTo("Priya S.");
        assertThat(com.nivas.seller.SellerSummary.displayName("Priya call:9876543210", SellerType.OWNER))
                .isEqualTo("Priya");
        assertThat(com.nivas.seller.SellerSummary.displayName("+91-98765-43210 a@b.in", SellerType.OWNER))
                .isEqualTo("Owner");
        assertThat(com.nivas.seller.SellerSummary.displayName("priya(at)gmail.com", SellerType.OWNER))
                .isEqualTo("Owner");
        assertThat(com.nivas.seller.SellerSummary.displayName("mybroker.in", SellerType.AGENT)).isEqualTo("Agent");
        // Unicode digits count as digits too.
        assertThat(com.nivas.seller.SellerSummary.displayName("Ravi \u0669\u0668\u0667", SellerType.OWNER))
                .isEqualTo("Ravi");
    }

    @Test
    @DisplayName("an agent's RERA number is shown only when it looks like one")
    void agentReraNumberMustLookLikeOne() {
        SellerProfile agent = new SellerProfile(UUID.randomUUID());
        agent.apply("Ravi Kumar", null, "AGENT", 1, true, "Southside Homes", "call 9876543210", "Karnataka", true);
        assertThat(com.nivas.seller.SellerSummary.of(agent).reraNumber()).isNull();
        agent.apply("Ravi Kumar", null, "AGENT", 2, true, "Southside Homes", "PRM/KA/RERA/1251/309/AG/180209/1",
                "Karnataka", true);
        assertThat(com.nivas.seller.SellerSummary.of(agent).reraNumber())
                .isEqualTo("PRM/KA/RERA/1251/309/AG/180209/1");
    }
}
