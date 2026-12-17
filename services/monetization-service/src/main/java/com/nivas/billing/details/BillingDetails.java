package com.nivas.billing.details;

import java.util.StringJoiner;
import java.util.UUID;

import com.nivas.billing.invoice.GstStates;

/**
 * What a buyer's invoices are made out to (§3.14 "Billing details").
 *
 * @param gstin     null for an unregistered buyer
 * @param stateCode the GST state code: the GSTIN's first two digits when
 *                  there is one, else the state the buyer chose. It is the
 *                  place of supply on their invoices.
 */
public record BillingDetails(UUID userId, String legalName, String gstin, String addressLine1, String addressLine2,
        String city, String stateCode, String pincode) {

    /** The address on one line, as an invoice prints it: "12 Residency Road, Bengaluru, Karnataka 560025". */
    public String addressOneLine() {
        StringJoiner line = new StringJoiner(", ");
        line.add(addressLine1);
        if (addressLine2 != null && !addressLine2.isBlank()) {
            line.add(addressLine2);
        }
        line.add(city);
        line.add(GstStates.name(stateCode) + " " + pincode);
        return line.toString();
    }
}
