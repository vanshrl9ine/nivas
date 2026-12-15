package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;

class LeadDedupeTest {

    @Test
    void signedInSeekerIsKeyedByUserNotPhone() {
        UUID seeker = UUID.randomUUID();
        assertThat(LeadDedupe.naturalKey(seeker, "+919876543210"))
                .isEqualTo(LeadDedupe.naturalKey(seeker, "9000000000"))
                .isEqualTo("u:" + seeker);
    }

    @Test
    void anonymousSeekerIsKeyedByPhoneWithCountryCodeIgnored() {
        assertThat(LeadDedupe.naturalKey(null, "+919876543210"))
                .isEqualTo(LeadDedupe.naturalKey(null, "9876543210"))
                .isEqualTo(LeadDedupe.naturalKey(null, "919876543210"))
                .isEqualTo("p:9876543210");
    }

    @Test
    void shortNumbersAreKeptWhole() {
        assertThat(LeadDedupe.naturalKey(null, "+1234567")).isEqualTo("p:1234567");
    }

    @Test
    void differentPhonesAreDifferentPeople() {
        assertThat(LeadDedupe.naturalKey(null, "9876543210")).isNotEqualTo(LeadDedupe.naturalKey(null, "9876543211"));
    }

    @Test
    void anonymousWithoutPhoneIsRejected() {
        assertThatThrownBy(() -> LeadDedupe.naturalKey(null, "+")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lockIsPerListingAndPerson() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        assertThat(LeadDedupe.lockName(a, "p:1")).isNotEqualTo(LeadDedupe.lockName(b, "p:1"))
                .isNotEqualTo(LeadDedupe.lockName(a, "p:2"));
    }
}
