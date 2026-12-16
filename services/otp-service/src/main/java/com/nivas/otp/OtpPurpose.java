package com.nivas.otp;

/**
 * Why a code was sent. Part of every key, so a code sent to sign in cannot be
 * replayed to confirm a phone change, and quotas are per address across all
 * purposes (abuse does not care which button was pressed).
 */
public enum OtpPurpose {
    LOGIN,
    VERIFY_PHONE,
    LEAD_CONTACT
}
