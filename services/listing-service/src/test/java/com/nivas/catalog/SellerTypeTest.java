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
}
