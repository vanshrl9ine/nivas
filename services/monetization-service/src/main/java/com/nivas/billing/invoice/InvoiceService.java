package com.nivas.billing.invoice;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.details.BillingDetails;
import com.nivas.billing.details.BillingDetailsRepository;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.config.BillingProperties;

/**
 * Issues the tax invoice for a paid order.
 *
 * <p>Runs inside the webhook's transaction ({@link Propagation#MANDATORY}), so
 * the invoice, the counter increment, the order's PAID status and the outbox
 * events commit or roll back as one. That is what makes the numbering gapless:
 * a payment that fails to fulfil gives its number back.
 */
@Service
public class InvoiceService {

    private static final Logger log = LoggerFactory.getLogger(InvoiceService.class);

    /** Financial years and invoice dates are Indian dates, whatever the server's zone. */
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final InvoiceRepository invoices;
    private final JdbcClient jdbc;
    private final BillingProperties settings;
    private final BillingDetailsRepository billingDetails;
    private final Clock clock;

    public InvoiceService(InvoiceRepository invoices, JdbcClient jdbc, BillingProperties settings,
            BillingDetailsRepository billingDetails, Clock clock) {
        this.invoices = invoices;
        this.billingDetails = billingDetails;
        this.jdbc = jdbc;
        this.settings = settings;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Invoice issue(PaymentOrder order) {
        var existing = invoices.findByOrderId(order.getId());
        if (existing.isPresent()) {
            return existing.get();
        }

        Instant issuedAt = order.getPaidAt() != null ? order.getPaidAt() : clock.instant();
        String financialYear = InvoiceNumbering.financialYear(LocalDate.ofInstant(issuedAt, INDIA));
        long sequence = nextSequence(financialYear);

        // Both parties as they are now (BE2-21): the invoice keeps these copies,
        // so a later edit of either only affects the next one.
        Optional<BillingDetails> buyer = billingDetails.find(order.getUserId());
        String sellerStateCode = settings.gstStateCode();
        String placeOfSupplyCode = placeOfSupply(buyer.orElse(null), order.getBuyerState(), sellerStateCode);
        GstBreakdown gst = GstBreakdown.inclusive(order.getAmountPaise(), settings.gstRatePercent(),
                sellerStateCode.equals(placeOfSupplyCode));
        Invoice.Parties parties = new Invoice.Parties(sellerStateCode, placeOfSupplyCode, settings.gstin(),
                settings.legalName(), settings.registeredAddress(),
                buyer.map(BillingDetails::legalName).orElse(null),
                buyer.map(BillingDetails::gstin).orElse(null),
                buyer.map(BillingDetails::addressOneLine).orElse(null));

        Invoice invoice = invoices.save(new Invoice(order.getId(), order.getUserId(),
                InvoiceNumbering.format(settings.invoicePrefix(), financialYear, sequence),
                financialYear, sequence, issuedAt,
                order.getSalesPackage().getCode(), order.getSalesPackage().getName(), order.getCurrency(),
                order.getListPricePaise(), order.getDiscountPaise(), order.getCouponCode(),
                gst, parties));

        log.info("Issued invoice {} for order {}", invoice.getInvoiceNumber(), order.getId());
        return invoice;
    }

    /**
     * Takes the next serial for a financial year.
     *
     * <p>The insert creates the year's counter on first use and is a no-op
     * afterwards; {@code FOR UPDATE} then holds the row until this transaction
     * ends, so concurrent payments queue here and each sees the previous one's
     * committed number. Not a sequence: see the migration for why.
     */
    private long nextSequence(String financialYear) {
        jdbc.sql("""
                INSERT INTO invoice_counters (financial_year, last_number) VALUES (:fy, 0)
                ON CONFLICT (financial_year) DO NOTHING
                """).param("fy", financialYear).update();

        long last = jdbc.sql("SELECT last_number FROM invoice_counters WHERE financial_year = :fy FOR UPDATE")
                .param("fy", financialYear)
                .query(Long.class)
                .single();

        long next = last + 1;
        jdbc.sql("UPDATE invoice_counters SET last_number = :next WHERE financial_year = :fy")
                .param("next", next)
                .param("fy", financialYear)
                .update();
        return next;
    }

    /**
     * The buyer's GST state: from their saved billing details (a GSTIN's
     * state, or the state they chose), else the state given at checkout, else
     * the seller's own.
     */
    static String placeOfSupply(BillingDetails buyer, String checkoutState, String sellerStateCode) {
        if (buyer != null) {
            return buyer.stateCode();
        }
        return GstStates.codeOf(checkoutState).orElse(sellerStateCode);
    }
}
