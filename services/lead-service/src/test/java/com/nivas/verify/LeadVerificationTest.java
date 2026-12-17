package com.nivas.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.common.SignedTokens;
import com.nivas.common.exception.ApiException;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.contracts.identity.Role;
import com.nivas.users.IdentityPhoneVerification;
import com.nivas.users.PhoneCheckProperties;
import com.nivas.users.UserContacts;
import com.nivas.users.VerifiedPhones;
import com.nivas.users.UserContacts.UserContact;

/** BE3-13 (F-28): when an enquiry needs a code, and what stands in for one. */
class LeadVerificationTest {

    static final String PHONE = "+919812345678";

    final LeadOtpClient otp = mock(LeadOtpClient.class);
    final RateLimiter rateLimiter = mock(RateLimiter.class);
    final UserContacts users = mock(UserContacts.class);
    final IdentityPhoneVerification identity = mock(IdentityPhoneVerification.class);
    final SignedTokens tokens = SignedTokens.withDevSecrets(
            Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC));

    LeadVerification verification(boolean required, String provider, String env) {
        return new LeadVerification(new LeadVerifyProperties(required, provider, env), otp, tokens, rateLimiter,
                new VerifiedPhones(users, identity, new PhoneCheckProperties(null, Duration.ofMillis(200),
                        Duration.ofMillis(20))));
    }

    LeadVerification required() {
        return verification(true, "logging", "test");
    }

    @Test
    void requiredWithoutACodeOrTokenAsksForOne() {
        assertThatThrownBy(() -> required().check(PHONE, null, null, null))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("otp_required"));
    }

    @Test
    void aWrongCodeIsRefusedAndARightOneReturnsAToken() {
        when(otp.verify(PHONE, "111111")).thenReturn(false);
        when(otp.verify(PHONE, "123456")).thenReturn(true);

        assertThatThrownBy(() -> required().check(PHONE, "111111", null, null))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("invalid_code"));

        LeadVerification.Result ok = required().check("98123 45678", " 123456 ", null, null);
        assertThat(ok.phoneVerified()).isTrue();
        assertThat(ok.verificationToken()).isNotBlank();
        // The token carries a hash of the number, never the number.
        assertThat(tokens.verify(SignedTokens.LEAD_VERIFY, ok.verificationToken()).orElseThrow())
                .containsEntry(LeadVerification.PHONE_CLAIM, LeadVerification.hash(PHONE))
                .doesNotContainValue(PHONE);
    }

    @Test
    void aTokenStandsInForTheCodeForTheSameNumberOnly() {
        when(otp.verify(PHONE, "123456")).thenReturn(true);
        String token = required().check(PHONE, "123456", null, null).verificationToken();

        LeadVerification.Result again = required().check(PHONE, null, token, null);
        assertThat(again.phoneVerified()).isTrue();
        assertThat(again.verificationToken()).isNotBlank();
        verify(otp).verify(anyString(), anyString());

        assertThatThrownBy(() -> required().check("+919800000009", null, token, null))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("otp_required"));
        assertThatThrownBy(() -> required().check(PHONE, null, "v1.forged.token", null))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("otp_required"));
    }

    @Test
    void aSignedInUserWithAVerifiedPhoneIsNeverAsked() {
        UUID userId = UUID.randomUUID();
        when(users.find(userId)).thenReturn(Optional.of(
                new UserContact(userId, "Ravi", null, "9812345678", true, Role.SEEKER, null, true)));

        LeadVerification.Result own = required().check(PHONE, null, null, userId);
        assertThat(own.phoneVerified()).isTrue();
        assertThat(own.verificationToken()).isNull();

        // Another number is taken, but not marked verified.
        LeadVerification.Result other = required().check("+919800000009", null, null, userId);
        assertThat(other.phoneVerified()).isFalse();
        verify(otp, never()).verify(anyString(), anyString());
    }

    @Test
    void aSignedInUserWithoutAVerifiedPhoneStillNeedsACode() {
        UUID userId = UUID.randomUUID();
        when(users.find(userId)).thenReturn(Optional.of(
                new UserContact(userId, "Una", null, PHONE, false, Role.SEEKER, null, true)));

        assertThatThrownBy(() -> required().check(PHONE, null, null, userId))
                .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.getCode()).isEqualTo("otp_required"));
    }

    /** DEC-108 b: an enquiry straight after verifying is not asked for a code because the replica lags. */
    @Test
    void aPhoneVerifiedMomentsAgoCountsOnceTheReplicaCatchesUp() {
        UUID userId = UUID.randomUUID();
        when(identity.verifiedNow(userId)).thenReturn(true);
        when(users.find(userId)).thenReturn(Optional.of(
                new UserContact(userId, "Una", null, null, false, Role.SEEKER, null, true)), Optional.of(
                new UserContact(userId, "Una", null, PHONE, true, Role.SEEKER, null, true)));

        assertThat(required().check(PHONE, null, null, userId).phoneVerified()).isTrue();
    }

    /** RC-BE-CORRECTNESS-3 (DEC-109 b): a replica that never catches up is 503, as for a reveal. */
    @Test
    void aReplicaThatNeverCatchesUpIsTemporarilyUnavailable() {
        UUID userId = UUID.randomUUID();
        when(identity.verifiedNow(userId)).thenReturn(true);
        when(users.find(userId)).thenReturn(Optional.of(
                new UserContact(userId, "Una", null, null, false, Role.SEEKER, null, true)));

        for (LeadVerification verification : java.util.List.of(required(), verification(false, "logging", "test"))) {
            assertThatThrownBy(() -> verification.check(PHONE, null, null, userId))
                    .isInstanceOfSatisfying(ApiException.class, ex -> {
                        assertThat(ex.getCode()).isEqualTo("temporarily_unavailable");
                        assertThat(ex.getStatus().value()).isEqualTo(503);
                    });
        }
        verify(otp, never()).verify(anyString(), anyString());
    }

    @Test
    void requiredOffOrSmsDisabledTakesTheEnquiryUnverified() {
        assertThat(verification(false, "logging", "test").check(PHONE, null, null, null))
                .isEqualTo(LeadVerification.Result.UNVERIFIED);
        // T-10: the logging stand-in does not count as SMS on staging or production.
        assertThat(verification(true, "logging", "production").check(PHONE, null, null, null))
                .isEqualTo(LeadVerification.Result.UNVERIFIED);
        assertThat(verification(true, null, "staging").check(PHONE, null, null, null))
                .isEqualTo(LeadVerification.Result.UNVERIFIED);
        // A real provider on production does.
        assertThat(new LeadVerifyProperties(true, "msg91", "production").active()).isTrue();
        assertThat(new LeadVerifyProperties(true, "logging", "local").active()).isTrue();
        assertThat(new LeadVerifyProperties(true, "logging", "").active()).isTrue();
    }

    @Test
    void aCodeIsStillHonouredWhenNotRequired() {
        when(otp.verify(PHONE, "123456")).thenReturn(true);
        LeadVerification.Result result = verification(false, "logging", "test").check(PHONE, "123456", null, null);
        assertThat(result.phoneVerified()).isTrue();
    }

    @Test
    void codesAreLimitedPerIpAndPerNumberBeforeOtpServiceIsAsked() {
        when(otp.send(PHONE)).thenReturn(30L);

        assertThat(required().requestCode("09812345678", "ip:10.0.0.1")).isEqualTo(30L);

        verify(rateLimiter).consume("lead-otp-ip", "ip:10.0.0.1", 5, Duration.ofHours(1));
        verify(rateLimiter).consume(eq("lead-otp-number"), eq(LeadVerification.hash(PHONE)), eq(3),
                eq(Duration.ofHours(1)));
        verify(otp).send(PHONE);
    }
}
