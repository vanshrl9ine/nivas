package com.nivas.users;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.contracts.identity.Role;
import com.nivas.users.UserContacts.UserContact;

/** DEC-108 b (W3-QA1-BE3-3): the replica's "no" is checked with identity before anyone is refused. */
class VerifiedPhonesTest {

    static final String PHONE = "+919812345678";

    final UUID userId = UUID.randomUUID();
    final UserContacts users = mock(UserContacts.class);
    final IdentityPhoneVerification identity = mock(IdentityPhoneVerification.class);
    final VerifiedPhones phones = new VerifiedPhones(users, identity,
            new PhoneCheckProperties(null, Duration.ofMillis(300), Duration.ofMillis(20)));

    UserContact contact(String phone, boolean verified, boolean enabled) {
        return new UserContact(userId, "Asha", null, phone, verified, Role.SEEKER, null, enabled);
    }

    @Test
    void aVerifiedReplicaAnswersWithoutAskingIdentity() {
        when(users.find(userId)).thenReturn(Optional.of(contact(PHONE, true, true)));

        assertThat(phones.find(userId)).hasValueSatisfying(found -> assertThat(found.phone()).isEqualTo(PHONE));
        verify(identity, never()).verifiedNow(any());
    }

    @Test
    void identitySayingNoOrNotAnsweringLeavesItUnverified() {
        when(users.find(userId)).thenReturn(Optional.of(contact(null, false, true)));
        when(identity.verifiedNow(userId)).thenReturn(false);

        assertThat(phones.find(userId)).isEmpty();
    }

    @Test
    void identitySayingYesWaitsForTheReplicaToBringTheNumber() {
        when(users.find(userId)).thenReturn(Optional.empty(), Optional.of(contact(null, false, true)),
                Optional.of(contact(PHONE, true, true)));
        when(identity.verifiedNow(userId)).thenReturn(true);

        assertThat(phones.find(userId)).hasValueSatisfying(found -> {
            assertThat(found.phone()).isEqualTo(PHONE);
            assertThat(found.hasVerifiedPhone()).isTrue();
        });
    }

    @Test
    void aReplicaThatStaysBehindIsReportedNotTakenAsUnverified() {
        when(users.find(userId)).thenReturn(Optional.of(contact(null, false, true)));
        when(identity.verifiedNow(userId)).thenReturn(true);

        long started = System.nanoTime();
        assertThatThrownBy(() -> phones.find(userId)).isInstanceOf(VerifiedPhones.ReplicaBehind.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void aDisabledAccountIsNeverVerifiedFromTheReplica() {
        when(users.find(userId)).thenReturn(Optional.of(contact(PHONE, true, false)));
        when(identity.verifiedNow(userId)).thenReturn(false);

        assertThat(phones.find(userId)).isEmpty();
    }
}
