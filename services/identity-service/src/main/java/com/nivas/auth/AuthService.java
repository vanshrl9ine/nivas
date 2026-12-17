package com.nivas.auth;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.admin.AdminBootstrap;
import com.nivas.auth.domain.User;
import com.nivas.auth.dto.AuthDtos.LoginRequest;
import com.nivas.auth.dto.AuthDtos.OtpRequestedResponse;
import com.nivas.auth.dto.AuthDtos.OtpVerifyRequest;
import com.nivas.auth.dto.AuthDtos.PhoneVerifyRequest;
import com.nivas.auth.dto.AuthDtos.RegisterRequest;
import com.nivas.auth.dto.AuthDtos.TokenResponse;
import com.nivas.auth.dto.AuthDtos.UserResponse;
import com.nivas.auth.jwt.JwtService;
import com.nivas.common.exception.ApiException.FieldError;
import com.nivas.common.exception.ConflictException;
import com.nivas.common.exception.ValidationException;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.identity.Role;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** BCrypt's input limit. */
    static final int MAX_PASSWORD_BYTES = 72;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RefreshTokenStore refreshTokenStore;
    private final OtpClient otpClient;
    private final UserEvents userEvents;
    private final AdminBootstrap adminBootstrap;
    private final RecentOtp recentOtp;

    private final AccountNotices notices;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService,
            RefreshTokenStore refreshTokenStore, OtpClient otpClient, UserEvents userEvents,
            AdminBootstrap adminBootstrap, RecentOtp recentOtp, AccountNotices notices) {
        this.notices = notices;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.refreshTokenStore = refreshTokenStore;
        this.otpClient = otpClient;
        this.userEvents = userEvents;
        this.adminBootstrap = adminBootstrap;
        this.recentOtp = recentOtp;
    }

    @Transactional
    public TokenResponse register(RegisterRequest request) {
        // BCrypt only reads 72 bytes and Spring's encoder throws beyond that,
        // which surfaced as a 500. Bytes, not characters: 25 "€" are 75 bytes.
        if (request.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new com.nivas.common.exception.BadRequestException(
                    "Password is too long; use at most 72 characters (fewer if it has non-Latin characters)");
        }
        if (userRepository.existsByEmailNormalised(request.email())) {
            // The unique index is still the real guard against a concurrent
            // duplicate; this check exists to return a decent message.
            throw new ConflictException("An account with that email already exists");
        }

        User user = new User(
                request.email().trim(),
                passwordEncoder.encode(request.password()),
                request.fullName().trim(),
                request.phone() == null || request.phone().isBlank() ? null : normalisePhone(request.phone()),
                selfAssignable(request.role()));

        User saved = userRepository.saveAndFlush(user);
        publish(saved, EventTypes.USER_REGISTERED);
        notices.welcome(saved);
        log.info("Registered user {} with role {}", saved.getId(), saved.getRole());
        return issueTokens(saved);
    }

    /**
     * Verifies credentials directly rather than going through
     * {@code AuthenticationManager}: the work is a repository lookup and one
     * password comparison, and doing it here keeps the failure mode uniform.
     *
     * <p>Not read-only: issuing tokens can change the account's role (see
     * {@link #issueTokens}).
     */
    @Transactional
    public TokenResponse login(LoginRequest request) {
        User user = userRepository.findByEmailNormalised(request.email()).orElse(null);

        // Always run the encoder, even when the user does not exist or has no
        // password, so the response time does not reveal which emails are registered.
        String storedHash = user != null && user.getPasswordHash() != null ? user.getPasswordHash() : PLACEHOLDER_HASH;
        boolean passwordMatches = passwordEncoder.matches(request.password(), storedHash);

        if (user == null || user.getPasswordHash() == null || !passwordMatches) {
            throw new BadCredentialsException("Invalid email or password");
        }
        if (!user.isEnabled()) {
            throw new BadCredentialsException("This account has been disabled");
        }
        return issueTokens(user);
    }

    /**
     * Step one of phone sign-in. The answer is the same whether or not the number
     * has an account, so this endpoint cannot be used to enumerate users.
     */
    public OtpRequestedResponse requestOtp(String rawPhone) {
        return requestOtp(rawPhone, null);
    }

    /** {@code channel} SMS (default, also when null) or WHATSAPP (BE3-20). */
    public OtpRequestedResponse requestOtp(String rawPhone, String channel) {
        String phone = normalisePhone(rawPhone);
        OtpClient.Sent sent = otpClient.send(phone, OtpClient.PURPOSE_LOGIN, channel);
        return new OtpRequestedResponse(mask(phone), sent.resendAfterSeconds(), sent.expiresInSeconds());
    }

    /**
     * Step two: a correct code signs the holder of that number in, creating the
     * account on first use. otp-service decides whether the code is right;
     * this service decides what a verified number means.
     */
    @Transactional
    public TokenResponse verifyOtp(OtpVerifyRequest request) {
        String phone = normalisePhone(request.phone());
        if (!otpClient.verify(phone, request.code())) {
            throw new BadCredentialsException("That code is wrong or has expired");
        }

        User user = userRepository.findByPhoneAndPhoneVerifiedTrue(phone).orElse(null);
        if (user == null) {
            String name = request.fullName() == null || request.fullName().isBlank()
                    ? "Nivas user" : request.fullName().trim();
            user = userRepository.saveAndFlush(User.fromVerifiedPhone(phone, name, selfAssignable(request.role())));
            publish(user, EventTypes.USER_REGISTERED);
            notices.welcome(user);
            log.info("Created user {} by phone sign-in", user.getId());
        }
        if (!user.isEnabled()) {
            throw new BadCredentialsException("This account has been disabled");
        }
        recentOtp.record(user.getId());
        return issueTokens(user);
    }

    /**
     * Exchanges a refresh token for a new pair, rotating the refresh token.
     *
     * <p>Rotation means a leaked refresh token is only useful until the legitimate
     * client next refreshes, at which point the stolen one is already revoked.
     */
    @Transactional
    public TokenResponse refresh(String refreshToken) {
        JwtService.ParsedToken parsed;
        try {
            parsed = jwtService.parseRefreshToken(refreshToken);
        } catch (JwtException | IllegalArgumentException ex) {
            throw new BadCredentialsException("Invalid refresh token");
        }

        // Check-and-revoke in one atomic step, so concurrent refreshes of the same
        // token cannot all succeed (see RefreshTokenStore#consume).
        if (!refreshTokenStore.consume(parsed.userId(), parsed.tokenId())) {
            throw new BadCredentialsException("This refresh token is no longer valid");
        }

        User user = userRepository.findById(parsed.userId())
                .orElseThrow(() -> new BadCredentialsException("Invalid refresh token"));
        if (!user.isEnabled()) {
            refreshTokenStore.revokeAll(user.getId());
            throw new BadCredentialsException("This account has been disabled");
        }

        return issueTokens(user);
    }

    public void logout(String refreshToken) {
        try {
            JwtService.ParsedToken parsed = jwtService.parseRefreshToken(refreshToken);
            refreshTokenStore.revoke(parsed.userId(), parsed.tokenId());
        } catch (JwtException | IllegalArgumentException ex) {
            // Logging out with a token that is already invalid is a success from
            // the caller's point of view; there is nothing left to revoke.
            log.debug("Logout called with an unparseable refresh token: {}", ex.getMessage());
        }
    }

    public long logoutEverywhere(UUID userId) {
        return refreshTokenStore.revokeAll(userId);
    }

    /**
     * Throws {@link AuthErrors.ReauthRequired} unless the caller just proved it
     * is the owner: {@code currentPassword} matching the account's, or (with no
     * password given) a code verified in the last 10 minutes. A wrong password
     * is the same refusal, not a fall-back to the code.
     */
    public void requireReauth(User user, String currentPassword) {
        if (currentPassword != null && !currentPassword.isEmpty()) {
            String hash = user.getPasswordHash() != null ? user.getPasswordHash() : PLACEHOLDER_HASH;
            boolean matches = currentPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                    <= MAX_PASSWORD_BYTES && passwordEncoder.matches(currentPassword, hash);
            if (matches && user.getPasswordHash() != null) {
                return;
            }
            throw new AuthErrors.ReauthRequired();
        }
        if (!recentOtp.within(user.getId())) {
            throw new AuthErrors.ReauthRequired();
        }
    }

    /**
     * {@code DELETE /auth/me} (F-31): after re-authentication the account is
     * anonymised and disabled, every session and pending reset is revoked, and
     * {@code user.updated} goes out with {@code enabled=false} and no contact
     * details (listing-service archives the listings, BE1-19).
     *
     * @return the deleted account, for the caller's audit
     */
    @Transactional
    public User deleteAccount(UUID userId, String currentPassword, java.time.Instant now) {
        User user = userRepository.findById(userId).filter(User::isEnabled)
                .orElseThrow(() -> new BadCredentialsException("This account no longer exists"));
        requireReauth(user, currentPassword);
        user.anonymise(now);
        User saved = userRepository.saveAndFlush(user);
        publish(saved, EventTypes.USER_UPDATED);
        refreshTokenStore.revokeAll(userId);
        recentOtp.forget(userId);
        log.info("User {} deleted their account", userId);
        return saved;
    }

    /**
     * A disabled or deleted account answers 401 here even while an access
     * token issued before the change is still within its lifetime.
     */
    @Transactional(readOnly = true)
    public UserResponse currentUser(UUID userId) {
        return userRepository.findById(userId)
                .filter(User::isEnabled)
                .map(UserResponse::from)
                // The token verified, so the user existed when it was issued.
                // Reaching here means the account was deleted mid-session.
                .orElseThrow(() -> new BadCredentialsException("This account no longer exists"));
    }

    /**
     * Step one of confirming a number for a signed-in account: texts a
     * {@code VERIFY_PHONE} code. Refused up front when the number is already
     * another account's verified phone, so no code is spent on it.
     */
    public void requestPhoneVerification(UUID userId, String rawPhone) {
        String phone = normalisePhone(rawPhone);
        // B3-W1-3: the answer is the same whether or not another account has
        // this number, so the request step cannot be used to look people up.
        // No code is spent on a taken number; verifyPhone, where the caller has
        // proved they hold the handset, is where "in use" is said.
        if (takenByAnother(phone, userId)) {
            log.info("User {} asked to verify a number another account has; no code sent", userId);
            return;
        }
        otpClient.send(phone, OtpClient.PURPOSE_VERIFY_PHONE);
    }

    /**
     * Step two: a correct code makes the number this account's verified phone
     * (replacing any earlier one) and tells the other services, whose seller
     * and contact replicas read {@code phoneVerified} (DEC-01 reveal rule).
     */
    @Transactional
    public UserResponse verifyPhone(UUID userId, PhoneVerifyRequest request) {
        String phone = normalisePhone(request.phone());
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new BadCredentialsException("This account no longer exists"));
        refuseIfAnotherAccountHas(phone, userId);
        if (!otpClient.verify(phone, request.code(), OtpClient.PURPOSE_VERIFY_PHONE)) {
            throw new AuthErrors.InvalidCode();
        }
        if (user.isPhoneVerified() && phone.equals(user.getPhone())) {
            // Re-confirming the account's own verified number is a re-auth
            // (F-31). Verifying a new number is not: a stolen session could
            // verify any phone its holder owns.
            recentOtp.record(userId);
            return UserResponse.from(user);
        }
        boolean replacing = user.isPhoneVerified();
        user.markPhoneVerified(phone);
        User saved;
        try {
            saved = userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            // Another account verified the same number between our check and
            // this write; the partial unique index decided.
            throw new AuthErrors.PhoneInUse();
        }
        publish(saved, EventTypes.USER_UPDATED);
        if (replacing) {
            // F-32 security notice: the account's verified number was replaced.
            notices.contactChanged(saved, "mobile number", null);
        }
        log.info("User {} verified a phone number", saved.getId());
        return UserResponse.from(saved);
    }

    private void refuseIfAnotherAccountHas(String phone, UUID userId) {
        if (takenByAnother(phone, userId)) {
            throw new AuthErrors.PhoneInUse();
        }
    }

    private boolean takenByAnother(String phone, UUID userId) {
        return userRepository.findByPhoneAndPhoneVerifiedTrue(phone).filter(other -> !other.getId().equals(userId))
                .isPresent();
    }

    /**
     * BCrypt reads 72 bytes at most; bean validation counts characters. Bytes,
     * not characters: 25 "€" are 75 bytes.
     */
    public static void checkPasswordBytes(String password, String field) {
        if (password != null && password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new ValidationException("Some fields need attention", java.util.List.of(new FieldError(field,
                    "Password is too long; use at most 72 characters (fewer if it has non-Latin characters)")));
        }
    }

    /**
     * Every sign-in, sign-up and refresh ends here, so this is where the
     * configured admin list is applied: the role in the new tokens is the role
     * the account should have now, not the one it had when it last signed in.
     */
    private TokenResponse issueTokens(User user) {
        user = adminBootstrap.reconcile(user);
        UUID tokenId = UUID.randomUUID();
        String accessToken = jwtService.issueAccessToken(user.getId(), user.getEmail(), user.getRole());
        String refreshToken = jwtService.issueRefreshToken(user.getId(), tokenId);
        refreshTokenStore.store(user.getId(), tokenId, jwtService.refreshTokenTtl());

        return TokenResponse.of(accessToken, refreshToken, jwtService.accessTokenTtl().toSeconds(),
                UserResponse.from(user));
    }

    /** Through the outbox, so other services learn of an account exactly when it commits. */
    private void publish(User user, String type) {
        userEvents.publish(user, type);
    }

    /** Self-registration cannot mint an ADMIN; anything unexpected becomes the least privileged role. */
    private static Role selfAssignable(Role requested) {
        return switch (requested == null ? Role.SEEKER : requested) {
            case OWNER -> Role.OWNER;
            case AGENT -> Role.AGENT;
            default -> Role.SEEKER;
        };
    }

    /**
     * One spelling per number, so "98765 43210", "+919876543210" and
     * "9876543210" are the same account. Ten digits are taken as Indian.
     *
     * <p>Leading zeros are dropped first: a trunk prefix ("09876543210") or an
     * international one ("0091...", "00091...") dials the same handset, and no
     * country code starts with 0. Without this each spelling had its own OTP
     * cooldown and quota, and could become a second account.
     */
    static String normalisePhone(String raw) {
        String digits = raw.replaceAll("[^0-9]", "").replaceFirst("^0+", "");
        if (digits.length() == 10) {
            digits = "91" + digits;
        }
        if (digits.length() < 11 || digits.length() > 15) {
            throw new com.nivas.common.exception.BadRequestException("Enter a valid mobile number");
        }
        return "+" + digits;
    }

    static String mask(String phone) {
        return phone.length() <= 4 ? phone : "*".repeat(phone.length() - 4) + phone.substring(phone.length() - 4);
    }

    /**
     * A real BCrypt hash of a value nobody knows, used to keep the timing of a
     * failed login roughly equal whether or not the account exists.
     */
    private static final String PLACEHOLDER_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";
}
