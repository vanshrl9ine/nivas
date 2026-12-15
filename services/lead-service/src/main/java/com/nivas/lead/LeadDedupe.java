package com.nivas.lead;

import java.util.UUID;

/**
 * The natural key of an enquiry: who is asking, independent of any client key.
 *
 * <p>An idempotency key only catches a retry of the <em>same request</em>. A
 * buyer who taps "Contact" on the listing page, then again from the shortlist
 * an hour later, sends two different requests about the same house. The owner
 * should see one enquiry, not two — duplicates inflate the lead count the owner
 * pays for and make the inbox look like spam.
 *
 * <p>Signed-in seekers are keyed by user id, so changing the phone field does not
 * make a "new" enquiry. Anonymous enquirers are keyed by phone, the one field a
 * genuine buyer cannot vary without becoming unreachable.
 *
 * <p>Where the check runs, and why not Redis: the lookup is a DB query under a
 * transaction-scoped advisory lock (see {@link LeadService}). A Redis
 * {@code SETNX} with a 24h TTL would also serialise concurrent submissions, but
 * it commits independently of the lead: if the insert then rolls back (listing
 * went inactive, constraint, crash), the key stays set and the buyer's real
 * enquiry is silently swallowed for a day. The lock and the row commit or roll
 * back together, and the window is simply a {@code created_at} predicate, so
 * there is no TTL to drift from the data.
 */
public final class LeadDedupe {

    /**
     * Ten digits is a national subscriber number in India (and NANP). Keeping only
     * the last ten makes "+91 98765 43210" and "9876543210" the same person. Two
     * different people whose numbers share the last ten digits enquiring about the
     * same listing within the window is not a realistic collision.
     */
    static final int SIGNIFICANT_PHONE_DIGITS = 10;

    private LeadDedupe() {
    }

    public static String naturalKey(UUID seekerId, String phone) {
        if (seekerId != null) {
            return "u:" + seekerId;
        }
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.isEmpty()) {
            throw new IllegalArgumentException("An anonymous enquiry needs a phone number");
        }
        if (digits.length() > SIGNIFICANT_PHONE_DIGITS) {
            digits = digits.substring(digits.length() - SIGNIFICANT_PHONE_DIGITS);
        }
        return "p:" + digits;
    }

    /** The advisory-lock name: one lock per (listing, person), not one global lock. */
    public static String lockName(UUID listingId, String naturalKey) {
        return "lead:" + listingId + ":" + naturalKey;
    }
}
