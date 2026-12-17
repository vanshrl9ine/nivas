package com.nivas.verify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;
import com.nivas.common.exception.ApiException;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.contact.SellerCard;
import com.nivas.users.UserContacts.UserContact;
import com.nivas.users.VerifiedPhones;

/**
 * F-28 verified enquiries (BE3-13): a code to the enquirer's phone the first
 * time, then a 30-day {@code leadverify} token that stands in for it. The token
 * holds only a hash of the number.
 */
@Component
public class LeadVerification {

    static final String PHONE_CLAIM = "ph";
    static final int CODES_PER_IP = 5;
    static final int CODES_PER_NUMBER = 3;

    /** 400 {@code otp_required}: F-28 is on and the enquiry has neither a code nor a token. */
    public static class OtpRequired extends ApiException {
        public OtpRequired() {
            super(HttpStatus.BAD_REQUEST, "otp_required",
                    "Enter the code we sent to your phone to send this enquiry.");
        }
    }

    /** 400 {@code invalid_code}. */
    public static class InvalidCode extends ApiException {
        public InvalidCode() {
            super(HttpStatus.BAD_REQUEST, "invalid_code", "That code is not right or has expired.");
        }
    }

    /**
     * 503 {@code temporarily_unavailable}: identity says the account's phone is
     * verified but the replica has not brought the number yet (DEC-109 b,
     * RC-BE-CORRECTNESS-3). Nothing is written; trying again shortly works.
     */
    public static class TemporarilyUnavailable extends ApiException {
        public TemporarilyUnavailable() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable",
                    "Your enquiry could not be sent right now. Try again shortly.");
        }
    }

    /** The outcome for one enquiry: whether its phone is verified, and the token to keep (if any). */
    public record Result(boolean phoneVerified, String verificationToken) {

        public static final Result UNVERIFIED = new Result(false, null);
    }

    private final LeadVerifyProperties properties;
    private final LeadOtpClient otp;
    private final SignedTokens tokens;
    private final RateLimiter rateLimiter;
    private final VerifiedPhones verifiedPhones;

    public LeadVerification(LeadVerifyProperties properties, LeadOtpClient otp, SignedTokens tokens,
            RateLimiter rateLimiter, VerifiedPhones verifiedPhones) {
        this.properties = properties;
        this.otp = otp;
        this.tokens = tokens;
        this.rateLimiter = rateLimiter;
        this.verifiedPhones = verifiedPhones;
    }

    /** {@code POST /properties/{id}/leads/otp}: 5 per IP and 3 per number an hour, then otp-service's own limits. */
    public long requestCode(String phone, String ipSubject) {
        String e164 = SellerCard.e164(phone);
        rateLimiter.consume("lead-otp-ip", ipSubject, CODES_PER_IP, Duration.ofHours(1));
        rateLimiter.consume("lead-otp-number", hash(e164), CODES_PER_NUMBER, Duration.ofHours(1));
        return otp.send(e164);
    }

    /**
     * Decides an enquiry. Order: a signed-in account whose verified phone is the
     * enquiry's phone; a valid token for this phone; a code; else, when F-28 is
     * active, 400 {@code otp_required}. A signed-in user with a verified phone is
     * never asked, even for another number (that number is then not verified).
     */
    public Result check(String phone, String otpCode, String verificationToken, UUID userId) {
        String e164 = SellerCard.e164(phone);
        Optional<UserContact> account = userId == null ? Optional.empty() : verifiedAccount(userId);
        if (account.isPresent() && SellerCard.e164(account.get().phone()).equals(e164)) {
            return new Result(true, null);
        }
        if (verificationToken != null && !verificationToken.isBlank() && tokenFor(e164, verificationToken)) {
            return new Result(true, issue(e164));
        }
        if (otpCode != null && !otpCode.isBlank()) {
            if (!otp.verify(e164, otpCode.strip())) {
                throw new InvalidCode();
            }
            return new Result(true, issue(e164));
        }
        if (account.isPresent() || !properties.active()) {
            return Result.UNVERIFIED;
        }
        throw new OtpRequired();
    }

    /**
     * DEC-108 b: the replica's "no" is checked with identity. A replica still
     * behind is 503, as for a reveal (DEC-109 b), not "unverified".
     */
    private Optional<UserContact> verifiedAccount(UUID userId) {
        try {
            return verifiedPhones.find(userId);
        } catch (VerifiedPhones.ReplicaBehind ex) {
            throw new TemporarilyUnavailable();
        }
    }

    private boolean tokenFor(String e164, String token) {
        return tokens.verify(SignedTokens.LEAD_VERIFY, token.strip())
                .map(claims -> hash(e164).equals(claims.get(PHONE_CLAIM)))
                .orElse(false);
    }

    private String issue(String e164) {
        return tokens.sign(SignedTokens.LEAD_VERIFY, Map.of(PHONE_CLAIM, hash(e164)), SignedTokens.LEAD_VERIFY_TTL);
    }

    static String hash(String e164) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("leadverify:" + e164).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
