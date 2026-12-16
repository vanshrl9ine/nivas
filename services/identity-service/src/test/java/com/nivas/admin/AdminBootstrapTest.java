package com.nivas.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import com.nivas.auth.UserEvents;
import com.nivas.auth.domain.User;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.OutboxRecorder;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

/** The rules of {@link AdminBootstrap}, with the database mocked. The real thing is in {@code AuthFlowIT}. */
class AdminBootstrapTest {

    private static final String ADMIN_EMAIL = "boss@example.test";

    private final AdminAudit audit = mock(AdminAudit.class);
    private final OutboxRecorder outbox = mock(OutboxRecorder.class);
    private final EntityManager entityManager = mock(EntityManager.class);

    private AdminBootstrap bootstrap(String environment, boolean requireVerifiedEmail, String... emails) {
        return new AdminBootstrap(new AdminBootstrapProperties(Arrays.asList(emails), requireVerifiedEmail),
                environment, audit, new UserEvents(outbox), entityManager);
    }

    private AdminBootstrap standard() {
        return bootstrap("local", true, " Boss@Example.TEST ", "", "second@example.test");
    }

    @Test
    void aListedVerifiedAccountIsPromotedAuditedAndPublished() {
        User user = user(ADMIN_EMAIL, true, Role.OWNER);

        standard().reconcile(user);

        assertThat(user.getRole()).isEqualTo(Role.ADMIN);
        verify(entityManager).refresh(user, LockModeType.PESSIMISTIC_WRITE);
        verify(entityManager).flush();
        verify(audit).recordSystem(AdminAudit.ADMIN_GRANTED, user.getId(), "OWNER", "ADMIN", "NIVAS_ADMIN_EMAILS");
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outbox).record(eq(Topics.USER), eq(EventTypes.USER_UPDATED), eq(user.getId().toString()), anyLong(),
                payload.capture());
        assertThat(((UserChanged) payload.getValue()).role()).isEqualTo(Role.ADMIN);
    }

    @Test
    void matchingIgnoresCaseAndSpacesInTheConfiguredList() {
        User user = user("BOSS@example.test", true, Role.SEEKER);
        standard().reconcile(user);
        assertThat(user.getRole()).isEqualTo(Role.ADMIN);
    }

    @Test
    void anUnverifiedEmailIsNotEnough() {
        User user = user(ADMIN_EMAIL, false, Role.SEEKER);

        standard().reconcile(user);

        assertThat(user.getRole()).isEqualTo(Role.SEEKER);
        verifyNoInteractions(entityManager, outbox);
        verify(audit, never()).recordSystem(anyString(), any(), any(), any(), any());
    }

    @Test
    void verificationCanBeWaivedOnALocalStackButNeverInProduction() {
        for (String waivable : List.of("local", "ci", "test", " CI ")) {
            User local = user(ADMIN_EMAIL, false, Role.SEEKER);
            bootstrap(waivable, false, ADMIN_EMAIL).reconcile(local);
            assertThat(local.getRole()).as(waivable).isEqualTo(Role.ADMIN);
        }

        // Fail safe (review B3-W0-2): staging, UAT, any other name and an
        // unset environment all require a verified email, waiver or not.
        for (String production : java.util.Arrays.asList("production", " Production ", "staging", "uat", "",
                null)) {
            User prod = user(ADMIN_EMAIL, false, Role.SEEKER);
            bootstrap(production, false, ADMIN_EMAIL).reconcile(prod);
            assertThat(prod.getRole()).as(String.valueOf(production)).isEqualTo(Role.SEEKER);
        }
    }

    @Test
    void unlistedAndPhoneOnlyAccountsAreLeftAloneWithoutAQuery() {
        User unlisted = user("someone@example.test", true, Role.OWNER);
        User phoneOnly = User.fromVerifiedPhone("+919876543210", "P", Role.SEEKER);
        ReflectionTestUtils.setField(phoneOnly, "id", UUID.randomUUID());

        standard().reconcile(unlisted);
        standard().reconcile(phoneOnly);

        assertThat(unlisted.getRole()).isEqualTo(Role.OWNER);
        assertThat(phoneOnly.getRole()).isEqualTo(Role.SEEKER);
        verifyNoInteractions(audit, entityManager, outbox);
    }

    @Test
    void anAdminStillListedIsNotTouched() {
        User user = user(ADMIN_EMAIL, true, Role.ADMIN);
        standard().reconcile(user);
        assertThat(user.getRole()).isEqualTo(Role.ADMIN);
        verifyNoInteractions(audit, entityManager, outbox);
    }

    @Test
    void removalFromTheListRestoresTheRoleHeldBeforeTheGrant() {
        User user = user("former@example.test", true, Role.ADMIN);
        when(audit.lastBootstrapChange(user.getId()))
                .thenReturn(Optional.of(new AdminAudit.Entry(AdminAudit.ADMIN_GRANTED, "AGENT", "ADMIN")));

        standard().reconcile(user);

        assertThat(user.getRole()).isEqualTo(Role.AGENT);
        verify(entityManager).refresh(user, LockModeType.PESSIMISTIC_WRITE);
        verify(audit).recordSystem(AdminAudit.ADMIN_REVOKED, user.getId(), "ADMIN", "AGENT", "NIVAS_ADMIN_EMAILS");
        verify(outbox).record(eq(Topics.USER), eq(EventTypes.USER_UPDATED), eq(user.getId().toString()), anyLong(),
                any());
    }

    @Test
    void anUnusableRecordedRoleFallsBackToSeeker() {
        User user = user("former@example.test", true, Role.ADMIN);
        when(audit.lastBootstrapChange(user.getId()))
                .thenReturn(Optional.of(new AdminAudit.Entry(AdminAudit.ADMIN_GRANTED, "ADMIN", "ADMIN")));
        standard().reconcile(user);
        assertThat(user.getRole()).isEqualTo(Role.SEEKER);
    }

    @Test
    void anAdminTheBootstrapDidNotCreateIsNeverDemoted() {
        User neverGranted = user("ops@example.test", true, Role.ADMIN);
        when(audit.lastBootstrapChange(neverGranted.getId())).thenReturn(Optional.empty());
        User alreadyRevoked = user("old@example.test", true, Role.ADMIN);
        when(audit.lastBootstrapChange(alreadyRevoked.getId()))
                .thenReturn(Optional.of(new AdminAudit.Entry(AdminAudit.ADMIN_REVOKED, "ADMIN", "OWNER")));

        standard().reconcile(neverGranted);
        standard().reconcile(alreadyRevoked);

        assertThat(neverGranted.getRole()).isEqualTo(Role.ADMIN);
        assertThat(alreadyRevoked.getRole()).isEqualTo(Role.ADMIN);
        verifyNoInteractions(entityManager, outbox);
        verify(audit, never()).recordSystem(anyString(), any(), any(), any(), any());
    }

    @Test
    void aConcurrentSignInThatAlreadyPromotedTheAccountWinsTheRace() {
        User user = user(ADMIN_EMAIL, true, Role.SEEKER);
        // The locked re-read sees another transaction's promotion.
        org.mockito.Mockito.doAnswer(call -> {
            user.setRole(Role.ADMIN);
            return null;
        }).when(entityManager).refresh(user, LockModeType.PESSIMISTIC_WRITE);

        standard().reconcile(user);

        assertThat(user.getRole()).isEqualTo(Role.ADMIN);
        verify(audit, never()).recordSystem(anyString(), any(), any(), any(), any());
        verifyNoInteractions(outbox);
    }

    @Test
    void noAddressesMeansNoAdminsAndBlanksAreIgnored() {
        assertThat(new AdminBootstrapProperties(List.of(), true).normalisedEmails()).isEmpty();
        assertThat(new AdminBootstrapProperties(null, true).normalisedEmails()).isEmpty();
        assertThat(new AdminBootstrapProperties(Arrays.asList(" ", null, "A@B.test "), true).normalisedEmails())
                .containsExactly("a@b.test");

        User user = user(ADMIN_EMAIL, true, Role.SEEKER);
        bootstrap("local", true).reconcile(user);
        assertThat(user.getRole()).isEqualTo(Role.SEEKER);
    }

    /** How {@code NIVAS_ADMIN_EMAILS} arrives: one comma-separated string, possibly empty. */
    @Test
    void theEnvironmentVariableBindsAsACommaSeparatedListAndIsOptional() {
        assertThat(bind(Map.of("nivas.identity.admin.emails", "")).normalisedEmails()).isEmpty();
        assertThat(bind(Map.of()).normalisedEmails()).isEmpty();
        assertThat(bind(Map.of()).requireVerifiedEmail()).isTrue();
        assertThat(bind(Map.of("nivas.identity.admin.emails", "Boss@Example.test, second@example.test"))
                .normalisedEmails()).containsExactlyInAnyOrder("boss@example.test", "second@example.test");
    }

    private static AdminBootstrapProperties bind(Map<String, String> source) {
        return new Binder(new MapConfigurationPropertySource(source))
                .bindOrCreate("nivas.identity.admin", AdminBootstrapProperties.class);
    }

    private static User user(String email, boolean emailVerified, Role role) {
        User user = new User(email, "hash", "Asha", null, role);
        user.setEmailVerified(emailVerified);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        return user;
    }
}
