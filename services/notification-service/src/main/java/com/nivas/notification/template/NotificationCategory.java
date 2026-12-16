package com.nivas.notification.template;

/**
 * What kind of message a template is (§3.17.3). Decides the email's
 * unsubscribe headers now and, with BE3-17, whether the recipient's
 * preferences let it through.
 */
public enum NotificationCategory {
    /** Needed to use the product (codes, receipts, leads); always sent, no unsubscribe. */
    TRANSACTIONAL,
    /** About the account's safety; always sent, no unsubscribe. */
    SECURITY,
    /** Saved-search and shortlist alerts; one-click unsubscribe from that alert. */
    ALERTS,
    /** About the recipient's own listings and plans; one-click category unsubscribe. */
    LISTING_UPDATES,
    /** Optional news; one-click category unsubscribe; off by default (BE3-17). */
    TIPS_AND_OFFERS;

    /** Whether an email of this category carries List-Unsubscribe. */
    public boolean unsubscribable() {
        return this == ALERTS || this == LISTING_UPDATES || this == TIPS_AND_OFFERS;
    }
}
