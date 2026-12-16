package com.nivas.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * Tax and invoicing settings.
 *
 * @param homeState      the seller of record's state; decides CGST+SGST versus IGST
 * @param gstRatePercent the rate every package is sold at. Prices are inclusive of it.
 * @param invoicePrefix  first segment of the invoice number, e.g. {@code NIV}
 */
@Validated
@ConfigurationProperties(prefix = "nivas.billing")
public record BillingProperties(
        @NotBlank @DefaultValue("Karnataka") String homeState,
        @Min(0) @Max(28) @DefaultValue("18") int gstRatePercent,
        @NotBlank @DefaultValue("NIV") String invoicePrefix) {
}
