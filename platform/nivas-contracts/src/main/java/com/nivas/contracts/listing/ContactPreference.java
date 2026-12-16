package com.nivas.contracts.listing;

/**
 * How a seller wants to be contacted.
 *
 * <p>PHONE_AND_ENQUIRY is today's behaviour: a signed-in buyer with a verified
 * phone may reveal the number, and anyone may send an enquiry. ENQUIRY_ONLY
 * sellers never have their number revealed.
 */
public enum ContactPreference {
    PHONE_AND_ENQUIRY,
    ENQUIRY_ONLY
}
