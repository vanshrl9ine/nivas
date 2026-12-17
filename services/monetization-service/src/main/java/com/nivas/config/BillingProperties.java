package com.nivas.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import com.nivas.billing.invoice.GstStates;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * Tax and invoicing settings: who the seller of record is, and how invoices
 * are numbered.
 *
 * <p>The seller's registration comes from the environment ({@code
 * NIVAS_GSTIN}, {@code NIVAS_GST_STATE_CODE}, {@code NIVAS_LEGAL_NAME},
 * {@code NIVAS_REGISTERED_ADDRESS}). Locally they may be empty, and an invoice
 * then says "GSTIN pending"; in production with paid plans on, the shared
 * production guard refuses to start without them.
 *
 * @param gstStateCode      the seller's GST state code; a buyer in the same
 *                          state is charged CGST+SGST, anyone else IGST.
 *                          Defaults to 29 (Karnataka).
 * @param gstin             the seller's GSTIN, printed on invoices; may be empty locally
 * @param legalName         the seller's legal name; may be empty locally
 * @param registeredAddress the seller's registered address; may be empty locally
 * @param gstRatePercent    the rate every package is sold at. Prices are inclusive of it.
 * @param invoicePrefix     first segment of the invoice number, e.g. {@code NIV}
 */
@Validated
@ConfigurationProperties(prefix = "nivas.billing")
public record BillingProperties(
        @NotBlank @DefaultValue("29") String gstStateCode,
        @DefaultValue("") String gstin,
        @DefaultValue("") String legalName,
        @DefaultValue("") String registeredAddress,
        @Min(0) @Max(28) @DefaultValue("18") int gstRatePercent,
        @NotBlank @DefaultValue("NIV") String invoicePrefix) {

    public BillingProperties {
        gstStateCode = gstStateCode == null ? null : gstStateCode.trim();
        if (gstStateCode != null && !gstStateCode.isEmpty() && !GstStates.isKnown(gstStateCode)) {
            throw new IllegalArgumentException("nivas.billing.gst-state-code (NIVAS_GST_STATE_CODE) is not a GST "
                    + "state code: " + gstStateCode);
        }
        gstin = gstin == null ? "" : gstin.trim();
        legalName = legalName == null ? "" : legalName.trim();
        registeredAddress = registeredAddress == null ? "" : registeredAddress.trim();
    }

    /** The seller's state by name, e.g. "Karnataka". */
    public String sellerStateName() {
        return GstStates.name(gstStateCode);
    }
}
