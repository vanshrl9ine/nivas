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

    private static SellerProfile profile(String role) {
        SellerProfile profile = new SellerProfile(UUID.randomUUID());
        profile.apply("Asha", null, role, 1);
        return profile;
    }

    @Test
    @DisplayName("the public seller block: short name, agency details for agents only")
    void summary() {
        SellerProfile owner = new SellerProfile(UUID.randomUUID());
        owner.apply("Priya  Sharma ", "+919800000000", "OWNER", 1, true, "Ignored Agency", "X", "Y");
        com.nivas.seller.SellerSummary ownerView = com.nivas.seller.SellerSummary.of(owner);
        assertThat(ownerView.displayName()).isEqualTo("Priya S.");
        assertThat(ownerView.phoneVerified()).isTrue();
        assertThat(ownerView.agencyName()).isNull();
        assertThat(ownerView.reraNumber()).isNull();

        SellerProfile agent = new SellerProfile(UUID.randomUUID());
        agent.apply("ravi kumar", null, "AGENT", 1, false, "Southside Homes", "PRM/1", "Karnataka");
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
}
