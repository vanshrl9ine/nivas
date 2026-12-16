package com.nivas.moderation;

/** Why a visitor reported a listing (§3.13). */
public enum ReportReason {
    ALREADY_GONE,
    WRONG_PRICE,
    WRONG_PHOTOS_OR_LOCATION,
    AGENT_AS_OWNER,
    FRAUD_ADVANCE_PAYMENT,
    OFFENSIVE,
    OTHER
}
