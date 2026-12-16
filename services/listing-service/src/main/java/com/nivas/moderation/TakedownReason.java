package com.nivas.moderation;

/** Why a moderator took a listing down (§3.13), with the words the seller is shown. */
public enum TakedownReason {
    FRAUD("it looked like a scam, for example asking for money before a visit"),
    MISLEADING("its details or photos were misleading"),
    DUPLICATE("it duplicated another listing"),
    PROHIBITED_CONTENT("it contained content our listing policy does not allow"),
    AGENT_AS_OWNER("it was posted by an agent as an owner"),
    LEGAL_REQUEST("we received a legal request about it"),
    OTHER("it broke our listing policy");

    private final String text;

    TakedownReason(String text) {
        this.text = text;
    }

    /** Completes "We removed your listing because …". */
    public String text() {
        return text;
    }
}
