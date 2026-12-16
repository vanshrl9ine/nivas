package com.nivas.auth;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * The identity errors the website branches on, each with its own stable
 * {@code code} (backlog §3.7).
 */
public final class AuthErrors {

    private AuthErrors() {
    }

    /** No code could be sent by text message right now: the provider is off, failing or out of budget. */
    public static class SmsUnavailable extends ApiException {
        public SmsUnavailable() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "sms_unavailable",
                    "We couldn't send a code right now. Try again in a few minutes.");
        }
    }

    /** Codes cannot be sent on the channel asked for (WhatsApp while it is switched off, BE3-20). */
    public static class ChannelUnavailable extends ApiException {
        public ChannelUnavailable() {
            super(HttpStatus.BAD_REQUEST, "channel_unavailable",
                    "We can't send codes on WhatsApp right now. Get the code by SMS instead.");
        }
    }

    /** A reset link or code that is unknown, used, replaced or expired. Never says which. */
    public static class InvalidToken extends ApiException {
        public InvalidToken(String message) {
            super(HttpStatus.BAD_REQUEST, "invalid_token", message);
        }
    }

    /** A phone verification code that is wrong or has expired. */
    public static class InvalidCode extends ApiException {
        public InvalidCode() {
            super(HttpStatus.BAD_REQUEST, "invalid_code", "That code is wrong or has expired");
        }
    }

    /** The number is already the verified phone of another account. */
    public static class PhoneInUse extends ApiException {
        public PhoneInUse() {
            super(HttpStatus.CONFLICT, "phone_in_use", "This number is already used by another account");
        }
    }

    /**
     * Deleting the account (and, from BE3-16, changing the password) needs
     * proof it is the owner: the current password, or a code verified in the
     * last 10 minutes.
     */
    public static class ReauthRequired extends ApiException {
        public ReauthRequired() {
            super(HttpStatus.FORBIDDEN, "reauth_required",
                    "Confirm it's you: enter your current password, or sign in again with a code sent to your phone");
        }
    }
}
