package com.nivas.lead.domain;

/**
 * The seller CRM's funnel.
 *
 * <p>Forward moves are free, and so is going back a step within an open lead
 * or reopening a closed one ("they called back"). What is refused is rewriting
 * history: nothing returns to NEW except a lead wrongly marked as spam, and a
 * spam lead must be un-marked before it is worked.
 */
public enum LeadStatus {
    NEW,
    CONTACTED,
    QUALIFIED,
    CLOSED,
    SPAM;

    public boolean canTransitionTo(LeadStatus target) {
        if (this == target) {
            return true;
        }
        return switch (this) {
            case NEW -> target != NEW;
            case CONTACTED -> target == QUALIFIED || target == CLOSED || target == SPAM;
            case QUALIFIED -> target == CONTACTED || target == CLOSED || target == SPAM;
            case CLOSED -> target == CONTACTED || target == QUALIFIED;
            case SPAM -> target == NEW;
        };
    }
}
