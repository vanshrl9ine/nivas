package com.nivas.auth;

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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.auth.PasswordResetTokens.Channel;
import com.nivas.auth.PasswordResetTokens.Live;
import com.nivas.auth.domain.User;
import com.nivas.auth.dto.AuthDtos.ForgotPasswordRequest;
import com.nivas.auth.dto.AuthDtos.ResetPasswordRequest;
import com.nivas.common.exception.ApiException.FieldError;
import com.nivas.common.exception.ValidationException;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

/**
 * Forgotten passwords: a link by email or a code by text message, valid 30
 * minutes, usable once.
 *
 * <p>What the caller can learn is kept to nothing: asking for a reset answers
 * the same way, in about the same time, whether or not an account matches, and
 * a bad link or code is one error whatever made it bad.
 *
 * <p>A completed reset signs the account out everywhere (every refresh token is
 * revoked), and an emailed-link reset also marks the email address verified:
 * the person just proved they read mail sent to it (DEC-30).
 *
 * <p>Neither the link token nor the code is ever logged here. They travel to
 * notification-service as template parameters, which it masks in its logs and
 * clears once the delivery is final.
 */
@Service
public class PasswordResetService {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);

    static final Duration TTL = Duration.ofMinutes(30);
    /** Wrong codes allowed before a texted code dies. */
    static final int MAX_CODE_ATTEMPTS = 5;

    static final String EMAIL_TEMPLATE = "auth.password_reset_email";
    static final String SMS_TEMPLATE = "auth.password_reset_sms";
    /** The web page that reads the token and POSTs it (DEC-16: a link never changes state on GET). */
    static final String RESET_PAGE = "/reset-password?token=";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository users;
    private final PasswordResetTokens tokens;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenStore refreshTokens;
    private final OutboxRecorder outbox;
    private final UserEvents userEvents;
    private final Clock clock;

    public PasswordResetService(UserRepository users, PasswordResetTokens tokens, PasswordEncoder passwordEncoder,
            RefreshTokenStore refreshTokens, OutboxRecorder outbox, UserEvents userEvents, Clock clock) {
        this.users = users;
        this.tokens = tokens;
        this.passwordEncoder = passwordEncoder;
        this.refreshTokens = refreshTokens;
        this.outbox = outbox;
        this.userEvents = userEvents;
        this.clock = clock;
    }

    /**
     * The address a request is about, normalised, for rate limiting: one
     * spelling per mailbox or handset. Validates that exactly one was given.
     */
    public static String addressOf(ForgotPasswordRequest request) {
        boolean hasEmail = request.email() != null && !request.email().isBlank();
        boolean hasPhone = request.phone() != null && !request.phone().isBlank();
        if (hasEmail == hasPhone) {
            throw new ValidationException("Enter your email address or your mobile number",
                    List.of(new FieldError(hasEmail ? "phone" : "email",
                            "Give an email address or a mobile number, not both")));
        }
        return hasEmail ? User.normaliseEmail(request.email()) : AuthService.normalisePhone(request.phone());
    }

    /** Step one. Sends a link or a code when an enabled account matches; otherwise does nothing, quietly. */
    @Transactional
    public void forgot(ForgotPasswordRequest request) {
        String address = addressOf(request);
        boolean byEmail = address.contains("@");
        Instant now = clock.instant();

        // The secret is made whether or not it will be sent, so both branches
        // do the same work up to the database writes.
        String secret = byEmail ? newLinkToken() : newCode();

        Optional<User> account = (byEmail ? users.findByEmailNormalised(address)
                : users.findByPhoneAndPhoneVerifiedTrue(address))
                .filter(User::isEnabled);
        if (account.isEmpty()) {
            return;
        }
        User user = account.get();
        Channel channel = byEmail ? Channel.EMAIL : Channel.SMS;
        tokens.supersede(user.getId(), channel, now);
        UUID tokenId = tokens.insert(user.getId(), channel, hash(user.getId(), channel, secret), now, now.plus(TTL));

        Map<String, String> params = byEmail
                ? Map.of("token", secret, "url", RESET_PAGE + secret, "expiresInMinutes", Long.toString(TTL.toMinutes()))
                : Map.of("code", secret, "expiresInMinutes", Long.toString(TTL.toMinutes()));
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, user.getId().toString(), 0,
                new NotificationRequested("password-reset:" + tokenId, byEmail ? EMAIL_TEMPLATE : SMS_TEMPLATE,
                        user.getId(), address, channel.name(), params));
        log.info("Password reset {} requested for user {}", channel, user.getId());
    }

    /**
     * Step two: sets the new password if the link or code is live, then signs
     * the account out everywhere.
     *
     * <p>A refused attempt still commits: a wrong code's attempt count must
     * stick, or the five-guess limit would roll back with every guess. Nothing
     * else is written before a refusal.
     */
    @Transactional(noRollbackFor = AuthErrors.InvalidToken.class)
    public void reset(ResetPasswordRequest request) {
        AuthService.checkPasswordBytes(request.newPassword(), "newPassword");
        Instant now = clock.instant();
        boolean byToken = request.token() != null && !request.token().isBlank();
        boolean byCode = request.phone() != null && !request.phone().isBlank()
                && request.code() != null && !request.code().isBlank();
        if (byToken == byCode) {
            throw new ValidationException("Use the link from the email, or your mobile number and the code",
                    List.of(new FieldError(byToken ? "code" : "token", "Give a link token, or a phone and code")));
        }

        User user = byToken ? spendLinkToken(request.token().trim(), now) : spendCode(request, now);
        if (!user.isEnabled()) {
            throw invalid();
        }

        tokens.spendAll(user.getId(), now);
        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        boolean newlyVerified = byToken && !user.isEmailVerified();
        if (newlyVerified) {
            user.setEmailVerified(true);
        }
        User saved = users.saveAndFlush(user);
        if (newlyVerified) {
            userEvents.publish(saved, EventTypes.USER_UPDATED);
        }
        // Old sessions end now. Redis is not part of the transaction; revoking
        // before commit at worst signs someone out of a reset that then fails.
        refreshTokens.revokeAll(saved.getId());
        log.info("Password reset completed for user {} by {}", saved.getId(), byToken ? "EMAIL" : "SMS");
    }

    private User spendLinkToken(String token, Instant now) {
        // The link token is self-contained: its hash finds the row.
        Live live = tokens.lockLiveEmailToken(hashLinkToken(token), now).orElseThrow(PasswordResetService::invalid);
        return users.findById(live.userId()).orElseThrow(PasswordResetService::invalid);
    }

    private User spendCode(ResetPasswordRequest request, Instant now) {
        String phone = AuthService.normalisePhone(request.phone());
        User user = users.findByPhoneAndPhoneVerifiedTrue(phone).orElseThrow(PasswordResetService::invalid);
        Live live = tokens.lockLiveSmsCode(user.getId(), now).orElseThrow(PasswordResetService::invalid);
        String candidate = hash(user.getId(), Channel.SMS, request.code());
        if (!MessageDigest.isEqual(candidate.getBytes(StandardCharsets.US_ASCII),
                live.secretHash().getBytes(StandardCharsets.US_ASCII))) {
            tokens.recordWrongCode(live.id(), MAX_CODE_ATTEMPTS, now);
            throw invalid();
        }
        return user;
    }

    private static AuthErrors.InvalidToken invalid() {
        return new AuthErrors.InvalidToken("This reset link or code is wrong, already used or expired. "
                + "Ask for a new one.");
    }

    /** 256 random bits, base64url: unguessable, and safe in a URL. */
    static String newLinkToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String newCode() {
        return String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
    }

    /**
     * Link tokens hash on their own (they are unique and looked up by hash);
     * codes are bound to the account, so the same six digits for two people
     * are two different hashes.
     */
    static String hash(UUID userId, Channel channel, String secret) {
        return channel == Channel.EMAIL ? hashLinkToken(secret) : sha256(userId + "|" + secret);
    }

    static String hashLinkToken(String token) {
        return sha256("link|" + token);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
