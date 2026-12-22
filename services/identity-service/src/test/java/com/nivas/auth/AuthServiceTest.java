package com.nivas.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import com.nivas.admin.AdminAudit;
import com.nivas.admin.AdminBootstrap;
import com.nivas.admin.AdminBootstrapProperties;
import com.nivas.auth.domain.User;
import com.nivas.auth.dto.AuthDtos.LoginRequest;
import com.nivas.auth.dto.AuthDtos.RegisterRequest;
import com.nivas.auth.dto.AuthDtos.TokenResponse;
import com.nivas.auth.jwt.JwtService;
import com.nivas.auth.jwt.SigningKeys;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ConflictException;
import com.nivas.config.IdentityProperties;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.OutboxRecorder;

import jakarta.persistence.EntityManager;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;

/**
 * {@link AuthService} with its collaborators mocked, plus the request rules
 * enforced by bean validation. Real JWTs and a real (cheap) BCrypt, so what is
 * asserted about tokens and hashes is what production does.
 */
class AuthServiceTest {

    private static final IdentityProperties PROPS = new IdentityProperties("nivas", null, "unit-key", List.of(),
            Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofMinutes(5));
    private static final JwtService JWT = new JwtService(new SigningKeys(PROPS), PROPS);
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();
    private static final String PASSWORD = "correct horse battery staple";

    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4));
    private final RefreshTokenStore refreshTokens = mock(RefreshTokenStore.class);
    private final OtpClient otp = mock(OtpClient.class);
    private final OutboxRecorder outbox = mock(OutboxRecorder.class);
    private final RecentOtp recentOtp = mock(RecentOtp.class);
    private AuthService service;

    @BeforeEach
    void setUp() {
        // No admin addresses configured: the bootstrap never changes a role here
        // (it has its own tests in AdminBootstrapTest).
        AdminBootstrap noAdmins = new AdminBootstrap(new AdminBootstrapProperties(List.of(), true), "local",
                mock(AdminAudit.class), new UserEvents(outbox), mock(EntityManager.class));
        service = new AuthService(users, encoder, JWT, refreshTokens, otp, new UserEvents(outbox), noAdmins,
                recentOtp, new AccountNotices(outbox, java.time.Clock.systemUTC()));
        when(users.saveAndFlush(any(User.class))).thenAnswer(call -> withId(call.getArgument(0)));
    }

    // ---- registration and password rules -----------------------------------------------------

    @Test
    void registerHashesThePasswordNormalisesAndPublishes() {
        TokenResponse response = service.register(
                new RegisterRequest("Asha@Example.TEST", PASSWORD, " Asha Rao ", "98765 43210", Role.OWNER));

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(users).saveAndFlush(saved.capture());
        User user = saved.getValue();
        assertThat(user.getEmail()).isEqualTo("asha@example.test");
        assertThat(user.getFullName()).isEqualTo("Asha Rao");
        assertThat(user.getPhone()).isEqualTo("+919876543210");
        assertThat(user.isPhoneVerified()).as("a typed-in phone proves nothing").isFalse();
        assertThat(user.getPasswordHash()).startsWith("$2").isNotEqualTo(PASSWORD);
        assertThat(encoder.matches(PASSWORD, user.getPasswordHash())).isTrue();

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(outbox).record(eq(Topics.USER), eq(EventTypes.USER_REGISTERED), eq(user.getId().toString()),
                eq(0L), event.capture());
        assertThat(event.getValue()).isEqualTo(new UserChanged(user.getId(), "asha@example.test", "Asha Rao",
                "+919876543210", false, Role.OWNER, true, false, null, null, null));

        assertThat(response.user().id()).isEqualTo(user.getId());
        verify(refreshTokens).store(eq(user.getId()), any(UUID.class), eq(Duration.ofDays(30)));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = { "ADMIN, SEEKER", "SEEKER, SEEKER", "null, SEEKER", "OWNER, OWNER",
            "AGENT, AGENT" })
    void selfRegistrationCannotChooseAdmin(Role requested, Role granted) {
        TokenResponse response = service.register(
                new RegisterRequest(UUID.randomUUID() + "@example.test", PASSWORD, "A", null, requested));
        assertThat(response.user().role()).isEqualTo(granted);
    }

    @Test
    void duplicateEmailIsAConflict() {
        when(users.existsByEmailNormalised("asha@example.test")).thenReturn(true);
        assertThatThrownBy(() -> service.register(
                new RegisterRequest("asha@example.test", PASSWORD, "A", null, null)))
                .isInstanceOf(ConflictException.class);
        verify(users, never()).saveAndFlush(any());
    }

    @Test
    void passwordsBeyondBcryptsSeventyTwoBytesAreRefusedNotTruncatedOrCrashed() {
        // 72 ASCII characters is fine.
        service.register(new RegisterRequest("a@example.test", "x".repeat(72), "A", null, null));

        // 25 three-byte characters pass the character-count rule but are 75 bytes.
        assertThatThrownBy(() -> service.register(
                new RegisterRequest("b@example.test", "€".repeat(25), "A", null, null)))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> service.register(
                new RegisterRequest("c@example.test", "x".repeat(73), "A", null, null)))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void registerRequestValidation() {
        assertThat(violations(new RegisterRequest("a@example.test", PASSWORD, "A", null, null))).isEmpty();
        assertThat(violations(new RegisterRequest("a@example.test", "x".repeat(11), "A", null, null)))
                .containsExactly("password");
        assertThat(violations(new RegisterRequest("a@example.test", "x".repeat(12), "A", null, null))).isEmpty();
        assertThat(violations(new RegisterRequest("a@example.test", "x".repeat(73), "A", null, null)))
                .containsExactly("password");
        assertThat(violations(new RegisterRequest("not-an-email", PASSWORD, "A", null, null)))
                .containsExactly("email");
        assertThat(violations(new RegisterRequest("a@example.test", PASSWORD, " ", null, null)))
                .containsExactly("fullName");
        assertThat(violations(new RegisterRequest("a@example.test", PASSWORD, "A", "12-34", null)))
                .containsExactly("phone");
        assertThat(violations(new RegisterRequest("a@example.test", PASSWORD, "A", "", null))).isEmpty();
    }

    // ---- login -------------------------------------------------------------------------------

    @Test
    void loginWithTheRightPasswordIssuesAPair() {
        User user = stored(new User("asha@example.test", encoder.encode(PASSWORD), "Asha", null, Role.SEEKER));
        when(users.findByEmailNormalised("Asha@example.test")).thenReturn(Optional.of(user));

        TokenResponse response = service.login(new LoginRequest("Asha@example.test", PASSWORD));

        assertThat(response.user().id()).isEqualTo(user.getId());
        assertThat(JWT.parseRefreshToken(response.refreshToken()).userId()).isEqualTo(user.getId());
    }

    @Test
    void unknownEmailStillPaysForAPasswordCheck() {
        when(users.findByEmailNormalised(anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.login(new LoginRequest("nobody@example.test", PASSWORD)))
                .isInstanceOf(BadCredentialsException.class).hasMessage("Invalid email or password");
        // Same work as a real account, so timing does not reveal who is registered.
        verify(encoder).matches(eq(PASSWORD), anyString());
        verifyNoInteractions(refreshTokens);
    }

    @Test
    void wrongPasswordPhoneOnlyAccountAndDisabledAccountCannotLogIn() {
        User user = stored(new User("asha@example.test", encoder.encode(PASSWORD), "Asha", null, Role.SEEKER));
        when(users.findByEmailNormalised("asha@example.test")).thenReturn(Optional.of(user));
        assertThatThrownBy(() -> service.login(new LoginRequest("asha@example.test", PASSWORD + "x")))
                .isInstanceOf(BadCredentialsException.class).hasMessage("Invalid email or password");

        User phoneOnly = stored(User.fromVerifiedPhone("+919876543210", "P", Role.SEEKER));
        when(users.findByEmailNormalised("phone@example.test")).thenReturn(Optional.of(phoneOnly));
        assertThatThrownBy(() -> service.login(new LoginRequest("phone@example.test", PASSWORD)))
                .isInstanceOf(BadCredentialsException.class).hasMessage("Invalid email or password");

        user.setEnabled(false);
        assertThatThrownBy(() -> service.login(new LoginRequest("asha@example.test", PASSWORD)))
                .isInstanceOf(BadCredentialsException.class).hasMessageContaining("disabled");
        verifyNoInteractions(refreshTokens);
    }

    // ---- refresh rotation --------------------------------------------------------------------

    @Test
    void refreshConsumesTheOldTokenAndStoresTheNewOne() {
        User user = stored(new User("a@example.test", "h", "A", null, Role.SEEKER));
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        UUID oldJti = UUID.randomUUID();
        when(refreshTokens.consume(user.getId(), oldJti)).thenReturn(true);

        TokenResponse response = service.refresh(JWT.issueRefreshToken(user.getId(), oldJti));

        UUID newJti = JWT.parseRefreshToken(response.refreshToken()).tokenId();
        assertThat(newJti).isNotEqualTo(oldJti);
        verify(refreshTokens).consume(user.getId(), oldJti);
        verify(refreshTokens).store(user.getId(), newJti, Duration.ofDays(30));
    }

    @Test
    void aTokenTheStoreNoLongerHoldsIsRejected() {
        UUID userId = UUID.randomUUID();
        UUID jti = UUID.randomUUID();
        when(refreshTokens.consume(userId, jti)).thenReturn(false);

        assertThatThrownBy(() -> service.refresh(JWT.issueRefreshToken(userId, jti)))
                .isInstanceOf(BadCredentialsException.class).hasMessageContaining("no longer valid");
        verify(refreshTokens, never()).store(any(), any(), any());
        verifyNoInteractions(users);
    }

    @Test
    void refreshForADisabledAccountRevokesEverySession() {
        User user = stored(new User("a@example.test", "h", "A", null, Role.SEEKER));
        user.setEnabled(false);
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        UUID jti = UUID.randomUUID();
        when(refreshTokens.consume(user.getId(), jti)).thenReturn(true);

        assertThatThrownBy(() -> service.refresh(JWT.issueRefreshToken(user.getId(), jti)))
                .isInstanceOf(BadCredentialsException.class).hasMessageContaining("disabled");
        verify(refreshTokens).revokeAll(user.getId());
        verify(refreshTokens, never()).store(any(), any(), any());
    }

    @Test
    void garbageAndAccessTokensCannotRefresh() {
        String access = JWT.issueAccessToken(UUID.randomUUID(), "a@example.test", Role.SEEKER);
        for (String token : Set.of("garbage", access, "")) {
            assertThatThrownBy(() -> service.refresh(token)).isInstanceOf(BadCredentialsException.class)
                    .hasMessage("Invalid refresh token");
        }
        verifyNoInteractions(refreshTokens);
    }

    @Test
    void logoutRevokesTheTokenAndToleratesGarbage() {
        UUID userId = UUID.randomUUID();
        UUID jti = UUID.randomUUID();
        service.logout(JWT.issueRefreshToken(userId, jti));
        verify(refreshTokens).revoke(userId, jti);

        service.logout("garbage");
        verify(refreshTokens).revoke(any(), any());
    }

    // ---- phone helpers -----------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({ "9876543210, +919876543210", "98765 43210, +919876543210", "+91 98765-43210, +919876543210",
            "919876543210, +919876543210", "+44 20 7946 0958, +442079460958",
            // API-14: trunk and international prefixes are the same handset.
            "09876543210, +919876543210", "0091 98765 43210, +919876543210", "00919876543210, +919876543210",
            "000919876543210, +919876543210", "+0919876543210, +919876543210",
            "0044 20 7946 0958, +442079460958" })
    void phoneNumbersHaveOneSpelling(String typed, String normalised) {
        assertThat(AuthService.normalisePhone(typed)).isEqualTo(normalised);
    }

    @ParameterizedTest
    @CsvSource({ "12345", "987654321", "1234567890123456", "00000000000", "00987654321" })
    void implausibleNumbersAreRejected(String typed) {
        assertThatThrownBy(() -> AuthService.normalisePhone(typed)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void maskShowsOnlyTheLastFourDigits() {
        assertThat(AuthService.mask("+919876543210")).isEqualTo("*********3210");
        assertThat(AuthService.mask("1234")).isEqualTo("1234");
    }

    // ---- re-authentication and deletion (BE3-04) ----------------------------------------------

    @Test
    void reauthAcceptsTheCurrentPasswordOrARecentCodeAndNothingElse() {
        User withPassword = stored(new User("a@example.test", encoder.encode(PASSWORD), "Asha", null, Role.OWNER));
        service.requireReauth(withPassword, PASSWORD);

        assertThatThrownBy(() -> service.requireReauth(withPassword, "not the password at all"))
                .isInstanceOf(AuthErrors.ReauthRequired.class)
                .satisfies(ex -> assertThat(((AuthErrors.ReauthRequired) ex).getCode()).isEqualTo("reauth_required"));
        // A wrong password does not fall back to a recent code.
        when(recentOtp.within(withPassword.getId())).thenReturn(true);
        assertThatThrownBy(() -> service.requireReauth(withPassword, "x".repeat(80)))
                .isInstanceOf(AuthErrors.ReauthRequired.class);
        service.requireReauth(withPassword, null);

        User phoneOnly = stored(User.fromVerifiedPhone("+919812300001", "Ravi", Role.SEEKER));
        assertThatThrownBy(() -> service.requireReauth(phoneOnly, null)).isInstanceOf(AuthErrors.ReauthRequired.class);
        assertThatThrownBy(() -> service.requireReauth(phoneOnly, "anything at all"))
                .isInstanceOf(AuthErrors.ReauthRequired.class);
        when(recentOtp.within(phoneOnly.getId())).thenReturn(true);
        service.requireReauth(phoneOnly, "");
    }

    @Test
    void deletingAnonymisesRevokesAndPublishesWithoutContactDetails() {
        User user = stored(new User("asha@example.test", encoder.encode(PASSWORD), "Asha Rao", "+919812300001",
                Role.OWNER));
        user.markPhoneVerified("+919812300001");
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        java.time.Instant now = java.time.Instant.parse("2026-12-16T10:00:00Z");

        User deleted = service.deleteAccount(user.getId(), PASSWORD, now);

        assertThat(deleted.isEnabled()).isFalse();
        assertThat(deleted.getDeletedAt()).isEqualTo(now);
        assertThat(deleted.getEmail()).isNull();
        assertThat(deleted.getPhone()).isNull();
        assertThat(deleted.getPasswordHash()).isNull();
        assertThat(deleted.getFullName()).isEqualTo(User.DELETED_NAME);
        verify(refreshTokens).revokeAll(user.getId());
        verify(recentOtp).forget(user.getId());
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(outbox).record(eq(Topics.USER), eq(EventTypes.USER_UPDATED), eq(user.getId().toString()),
                org.mockito.ArgumentMatchers.anyLong(), event.capture());
        UserChanged changed = (UserChanged) event.getValue();
        assertThat(changed.enabled()).isFalse();
        assertThat(changed.email()).isNull();
        assertThat(changed.phone()).isNull();
        assertThat(changed.phoneVerified()).isFalse();
        assertThat(changed.deleted()).isTrue();
        assertThat(changed.toString()).doesNotContain("asha@example.test", "9812300001", "Asha");

        // Once deleted, there is nothing left to delete.
        assertThatThrownBy(() -> service.deleteAccount(user.getId(), PASSWORD, now))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void aWrongPasswordDeletesNothing() {
        User user = stored(new User("asha@example.test", encoder.encode(PASSWORD), "Asha Rao", null, Role.OWNER));
        when(users.findById(user.getId())).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> service.deleteAccount(user.getId(), "wrong password here", java.time.Instant.now()))
                .isInstanceOf(AuthErrors.ReauthRequired.class);
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getEmail()).isEqualTo("asha@example.test");
        verifyNoInteractions(outbox);
        verify(refreshTokens, never()).revokeAll(any());
    }

    @Test
    void aDeactivatedAccountsEventsCarryNoContactDetails() {
        User user = stored(new User("asha@example.test", "hash", "Asha Rao", "+919812300001", Role.AGENT));
        user.markPhoneVerified("+919812300001");
        user.setEmailVerified(true);
        user.setEnabled(false);

        UserChanged changed = UserEvents.payload(user);

        assertThat(changed.email()).isNull();
        assertThat(changed.phone()).isNull();
        assertThat(changed.phoneVerified()).isFalse();
        assertThat(changed.emailVerified()).isFalse();
        assertThat(changed.enabled()).isFalse();
        assertThat(changed.role()).isEqualTo(Role.AGENT);
        assertThat(changed.deleted()).as("a deactivation deletes nothing").isFalse();
    }

    @Test
    void codesThatProveTheAccountsPhoneCountAsReauthAndANewNumberDoesNot() {
        User user = stored(User.fromVerifiedPhone("+919812300001", "Ravi", Role.SEEKER));
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        when(users.findByPhoneAndPhoneVerifiedTrue(anyString())).thenReturn(Optional.empty());
        when(users.findByPhoneAndPhoneVerifiedTrue("+919812300001")).thenReturn(Optional.of(user));
        when(otp.verify(anyString(), anyString())).thenReturn(true);
        when(otp.verify(anyString(), anyString(), anyString())).thenReturn(true);

        service.verifyOtp(new com.nivas.auth.dto.AuthDtos.OtpVerifyRequest("9812300001", "424242", null, null));
        verify(recentOtp, org.mockito.Mockito.times(1)).record(user.getId());

        service.verifyPhone(user.getId(), new com.nivas.auth.dto.AuthDtos.PhoneVerifyRequest("9812300002", "424242"));
        verify(recentOtp, org.mockito.Mockito.times(1)).record(user.getId());

        service.verifyPhone(user.getId(), new com.nivas.auth.dto.AuthDtos.PhoneVerifyRequest("9812300002", "424242"));
        verify(recentOtp, org.mockito.Mockito.times(2)).record(user.getId());
    }

    @Test
    void askingToVerifyATakenNumberLooksLikeAnyOtherRequestButSendsNoCode() {
        User other = stored(User.fromVerifiedPhone("+919812300001", "Ravi", Role.SEEKER));
        User me = stored(new User("a@example.test", "h", "A", null, Role.SEEKER));
        when(users.findByPhoneAndPhoneVerifiedTrue(anyString())).thenReturn(Optional.empty());
        when(users.findByPhoneAndPhoneVerifiedTrue("+919812300001")).thenReturn(Optional.of(other));

        service.requestPhoneVerification(me.getId(), "9812300001");
        verify(otp, org.mockito.Mockito.never()).send(anyString(), anyString());

        service.requestPhoneVerification(me.getId(), "9812300002");
        verify(otp).send("+919812300002", OtpClient.PURPOSE_VERIFY_PHONE);
        // The step where the handset is proved still says so.
        when(otp.verify(anyString(), anyString(), anyString())).thenReturn(true);
        when(users.findById(me.getId())).thenReturn(Optional.of(me));
        assertThatThrownBy(() -> service.verifyPhone(me.getId(),
                new com.nivas.auth.dto.AuthDtos.PhoneVerifyRequest("9812300001", "424242")))
                .isInstanceOf(AuthErrors.PhoneInUse.class);
    }

    @Test
    void theDeleteRequestNeedsTheTypedConfirmation() {
        assertThat(VALIDATOR.validate(new com.nivas.auth.dto.AuthDtos.DeleteAccountRequest("DELETE", null))).isEmpty();
        assertThat(VALIDATOR.validate(new com.nivas.auth.dto.AuthDtos.DeleteAccountRequest("delete", PASSWORD)))
                .extracting(v -> v.getPropertyPath().toString()).containsExactly("confirm");
        assertThat(VALIDATOR.validate(new com.nivas.auth.dto.AuthDtos.DeleteAccountRequest(null, PASSWORD)))
                .extracting(v -> v.getPropertyPath().toString()).containsExactly("confirm");
    }

    // ---- helpers -----------------------------------------------------------------------------

    private static User withId(User user) {
        if (user.getId() == null) {
            ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        }
        return user;
    }

    private static User stored(User user) {
        return withId(user);
    }

    private static List<String> violations(RegisterRequest request) {
        return VALIDATOR.validate(request).stream().map(ConstraintViolation::getPropertyPath)
                .map(Object::toString).sorted().toList();
    }
}
