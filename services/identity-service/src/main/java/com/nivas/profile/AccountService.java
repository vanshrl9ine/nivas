package com.nivas.profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.auth.AccountNotices;
import com.nivas.auth.AuthErrors;
import com.nivas.auth.AuthService;
import com.nivas.auth.PasswordResetTokens;
import com.nivas.auth.RefreshTokenStore;
import com.nivas.auth.UserEvents;
import com.nivas.auth.UserRepository;
import com.nivas.auth.domain.User;
import com.nivas.auth.dto.AuthDtos.UserResponse;
import com.nivas.auth.jwt.JwtService;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ApiException.FieldError;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ValidationException;
import com.nivas.common.text.ContactDetails;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.identity.Role;
import com.nivas.profile.ProfileDtos.ProfileUpdate;

/**
 * The account page's writes (BE3-16, F-31, F-30): profile and agent fields, a
 * new email confirmed by link, and setting or changing the password after
 * re-authentication.
 */
@Service
public class AccountService {

    private static final Logger log = LoggerFactory.getLogger(AccountService.class);

    static final Duration EMAIL_LINK_TTL = Duration.ofHours(1);
    static final int MIN_PASSWORD_CHARS = 12;
    static final int MAX_PASSWORD_CHARS = 72;
    /**
     * Field error code for an agency name that carries a phone, email, link or
     * "WhatsApp me": the name is shown publicly next to an agent's listings, and
     * it is checked by the same detector as a listing's text (DEC-108 h).
     */
    static final String CONTACT_DETAILS = "contact_details";

    /**
     * The pre-DEC-108 agency check, kept as extra hardening (RC-BE-SECURITY-3,
     * DEC-115 f): a run of digits split by spaces, brackets, dots, plus or
     * hyphens. It refuses only a run of nine or more digits in two or more
     * groups, such as "987 - 654 - 3210" or "1800 123 4567", which the shared
     * detector lets through. An unbroken reference number such as
     * "202612170044" stays allowed (W3-QA1-BE3-4), and so does a year range.
     */
    private static final Pattern DIGIT_RUN = Pattern.compile("[0-9][0-9 ().+-]{8,}[0-9]");

    /** 400 {@code invalid_rera_number}. */
    public static class InvalidReraNumber extends ApiException {
        public InvalidReraNumber() {
            super(HttpStatus.BAD_REQUEST, "invalid_rera_number",
                    "That does not look like a RERA agent registration number for the state you chose.");
        }
    }

    /** 409 {@code email_in_use}. */
    public static class EmailInUse extends ApiException {
        public EmailInUse() {
            super(HttpStatus.CONFLICT, "email_in_use", "Another account already uses that email address.");
        }
    }

    /** 400 {@code weak_password}. */
    public static class WeakPassword extends ApiException {
        public WeakPassword() {
            super(HttpStatus.BAD_REQUEST, "weak_password",
                    "Use a password of 12 to 72 characters; a few unrelated words work well.");
        }
    }

    private final UserRepository users;
    private final AuthService authService;
    private final EmailVerificationTokens emailTokens;
    private final PasswordResetTokens resetTokens;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenStore refreshTokens;
    private final JwtService jwtService;
    private final UserEvents userEvents;
    private final AccountNotices notices;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public AccountService(UserRepository users, AuthService authService, EmailVerificationTokens emailTokens,
            PasswordResetTokens resetTokens, PasswordEncoder passwordEncoder, RefreshTokenStore refreshTokens,
            JwtService jwtService, UserEvents userEvents, AccountNotices notices, Clock clock) {
        this.users = users;
        this.authService = authService;
        this.emailTokens = emailTokens;
        this.resetTokens = resetTokens;
        this.passwordEncoder = passwordEncoder;
        this.refreshTokens = refreshTokens;
        this.jwtService = jwtService;
        this.userEvents = userEvents;
        this.notices = notices;
        this.clock = clock;
    }

    /**
     * {@code PATCH /auth/me/profile}: only the fields present change; an empty
     * string clears an agent field. Seller type is self-declared (OWNER or
     * AGENT); an administrator's role is not changed here.
     */
    @Transactional
    public UserResponse updateProfile(UUID userId, ProfileUpdate update) {
        User user = enabled(userId);
        boolean changed = false;

        if (update.fullName() != null) {
            String name = update.fullName().strip();
            if (name.isEmpty()) {
                throw field("fullName", "required", "Enter your name");
            }
            changed |= !name.equals(user.getFullName());
            user.setFullName(name);
        }
        if (update.sellerType() != null) {
            if (update.sellerType() != Role.OWNER && update.sellerType() != Role.AGENT) {
                throw field("sellerType", "invalid_parameter", "Choose OWNER or AGENT");
            }
            if (user.getRole() == Role.ADMIN) {
                throw new BadRequestException("An administrator's role is not changed from the profile");
            }
            changed |= user.getRole() != update.sellerType();
            user.setRole(update.sellerType());
        }
        if (update.agencyName() != null || update.agentReraNumber() != null || update.agentReraState() != null) {
            String agency = update.agencyName() != null ? blankToNull(update.agencyName()) : user.getAgencyName();
            String state = update.agentReraState() != null ? blankToNull(update.agentReraState())
                    : user.getAgentReraState();
            String number = update.agentReraNumber() != null ? blankToNull(update.agentReraNumber())
                    : user.getAgentReraNumber();
            if (agency != null && (ContactDetails.contains(agency) || splitDigitRun(agency))) {
                throw field("agencyName", CONTACT_DETAILS, "Leave contact details out of the agency name");
            }
            if (number != null) {
                number = ReraNumbers.normalise(number, state).orElseThrow(InvalidReraNumber::new);
            }
            changed |= !Objects.equals(agency, user.getAgencyName()) || !Objects.equals(number,
                    user.getAgentReraNumber()) || !Objects.equals(state, user.getAgentReraState());
            user.setAgentProfile(agency, number, state);
        }
        if (!changed) {
            return UserResponse.from(user);
        }
        User saved = users.saveAndFlush(user);
        userEvents.publish(saved, EventTypes.USER_UPDATED);
        log.info("User {} updated their profile", userId);
        return UserResponse.from(saved);
    }

    /**
     * {@code POST /auth/me/email}: sends a confirmation link to {@code email}.
     * The account's email does not change until that link is confirmed
     * (review B3-W0-3); a newer request spends older links.
     */
    @Transactional
    public void requestEmail(UUID userId, String rawEmail) {
        User user = enabled(userId);
        String email = User.normaliseEmail(rawEmail);
        if (email.equals(user.getEmail()) && user.isEmailVerified()) {
            return;
        }
        if (users.findByEmailNormalised(email).filter(other -> !other.getId().equals(userId)).isPresent()) {
            throw new EmailInUse();
        }
        Instant now = clock.instant();
        String token = newLinkToken();
        emailTokens.supersede(userId, now);
        UUID tokenId = emailTokens.insert(userId, email, hash(token), now, now.plus(EMAIL_LINK_TTL));
        notices.confirmEmail(user, tokenId, email, token, EMAIL_LINK_TTL.toMinutes());
        log.info("User {} asked to confirm an email address", userId);
    }

    /**
     * {@code POST /auth/email/verify}: the address in the link becomes the
     * account's email, verified, in one update. The previous address (if it was
     * confirmed) is told, and old password-reset links to it stop working.
     *
     * @return the confirmed address
     */
    @Transactional
    public String verifyEmail(String token) {
        Instant now = clock.instant();
        EmailVerificationTokens.Live live = emailTokens.lockLive(hash(token.strip()), now)
                .orElseThrow(EmailVerification::invalid);
        User user = users.findById(live.userId()).filter(User::isEnabled).orElseThrow(EmailVerification::invalid);
        if (users.findByEmailNormalised(live.email()).filter(other -> !other.getId().equals(user.getId()))
                .isPresent()) {
            throw new EmailInUse();
        }
        String previous = user.getEmail();
        boolean previousConfirmed = user.isEmailVerified();
        boolean changed = !live.email().equals(previous);

        emailTokens.supersede(user.getId(), now);
        user.confirmEmail(live.email());
        User saved;
        try {
            saved = users.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            throw new EmailInUse();
        }
        userEvents.publish(saved, EventTypes.USER_UPDATED);
        if (changed && previous != null) {
            resetTokens.supersede(saved.getId(), PasswordResetTokens.Channel.EMAIL, now);
            notices.contactChanged(saved, "email address", previousConfirmed ? previous : null);
        }
        log.info("User {} confirmed an email address", saved.getId());
        return saved.getEmail();
    }

    /**
     * {@code POST /auth/me/password}: an account with a password must give it;
     * a phone-only account must have verified a code in the last 10 minutes.
     * Every other session is signed out; the one named by
     * {@code keepRefreshToken} (the caller's own) stays signed in.
     */
    @Transactional
    public void changePassword(UUID userId, String currentPassword, String newPassword, String keepRefreshToken) {
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_CHARS
                || newPassword.length() > MAX_PASSWORD_CHARS
                || newPassword.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_CHARS
                || newPassword.isBlank()) {
            throw new WeakPassword();
        }
        User user = enabled(userId);
        if (user.hasPassword() && (currentPassword == null || currentPassword.isEmpty())) {
            throw new AuthErrors.ReauthRequired();
        }
        authService.requireReauth(user, currentPassword);

        Instant now = clock.instant();
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        User saved = users.saveAndFlush(user);
        resetTokens.spendAll(saved.getId(), now);
        notices.passwordChanged(saved);
        refreshTokens.revokeAllExcept(saved.getId(), ownSession(saved.getId(), keepRefreshToken));
        log.info("User {} {} their password", saved.getId(), currentPassword == null ? "set" : "changed");
    }

    private UUID ownSession(UUID userId, String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return null;
        }
        try {
            JwtService.ParsedToken parsed = jwtService.parseRefreshToken(refreshToken);
            return parsed.userId().equals(userId) ? parsed.tokenId() : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private User enabled(UUID userId) {
        return users.findById(userId).filter(User::isEnabled)
                .orElseThrow(() -> new BadCredentialsException("This account no longer exists"));
    }

    static boolean splitDigitRun(String text) {
        java.util.regex.Matcher run = DIGIT_RUN.matcher(text);
        while (run.find()) {
            String found = run.group();
            long digits = found.chars().filter(Character::isDigit).count();
            if (digits >= 9 && found.chars().anyMatch(c -> !Character.isDigit(c))) {
                return true;
            }
        }
        return false;
    }

    private static ValidationException field(String name, String code, String message) {
        return new ValidationException("Some fields need attention", List.of(new FieldError(name, code, message)));
    }

    private static String blankToNull(String value) {
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /** 256 random bits, base64url. */
    private String newLinkToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("email-verify:" + token).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class EmailVerification {
        static AuthErrors.InvalidToken invalid() {
            return new AuthErrors.InvalidToken("This link has expired or was already used. Ask for a new one.");
        }
    }
}
