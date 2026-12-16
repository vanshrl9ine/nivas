package com.nivas.billing.invoice;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * A tax invoice for one paid order. Immutable once issued: a correction is a
 * credit note, never an edit, so there are no setters.
 *
 * <p>Package name, prices and tax are copied rather than joined, for the same
 * reason the order copies its price: the invoice must say what it said on the
 * day it was issued, whatever happens to the catalogue afterwards. The same
 * goes for both parties (BE2-21): the buyer's billing details and the seller's
 * registration are copied at issue, so editing either later changes only the
 * next invoice. The database refuses any UPDATE of this table (V11).
 */
@Entity
@Table(name = "invoices")
public class Invoice {

    @Id
    @GeneratedValue
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "order_id", nullable = false, updatable = false)
    private UUID orderId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "invoice_number", nullable = false, updatable = false, length = 32)
    private String invoiceNumber;

    @Column(name = "financial_year", nullable = false, updatable = false, length = 7)
    private String financialYear;

    @Column(name = "sequence_number", nullable = false, updatable = false)
    private long sequenceNumber;

    @Column(name = "issued_at", nullable = false, updatable = false)
    private Instant issuedAt;

    @Column(name = "package_code", nullable = false, updatable = false, length = 48)
    private String packageCode;

    @Column(name = "package_name", nullable = false, updatable = false, length = 80)
    private String packageName;

    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "list_price_paise", nullable = false, updatable = false)
    private long listPricePaise;

    @Column(name = "discount_paise", nullable = false, updatable = false)
    private long discountPaise;

    @Column(name = "coupon_code", updatable = false, length = 32)
    private String couponCode;

    @Column(name = "total_paise", nullable = false, updatable = false)
    private long totalPaise;

    @Column(name = "taxable_paise", nullable = false, updatable = false)
    private long taxablePaise;

    @Column(name = "cgst_paise", nullable = false, updatable = false)
    private long cgstPaise;

    @Column(name = "sgst_paise", nullable = false, updatable = false)
    private long sgstPaise;

    @Column(name = "igst_paise", nullable = false, updatable = false)
    private long igstPaise;

    @Column(name = "gst_rate_percent", nullable = false, updatable = false)
    private short gstRatePercent;

    @Enumerated(EnumType.STRING)
    @Column(name = "supply_type", nullable = false, updatable = false, length = 8)
    private GstBreakdown.SupplyType supplyType;

    @Column(name = "seller_state", nullable = false, updatable = false, length = 80)
    private String sellerState;

    @Column(name = "place_of_supply", nullable = false, updatable = false, length = 80)
    private String placeOfSupply;

    /** GST state codes (V11); null on invoices issued before. */
    @Column(name = "place_of_supply_code", updatable = false, length = 2)
    private String placeOfSupplyCode;

    @Column(name = "seller_state_code", updatable = false, length = 2)
    private String sellerStateCode;

    /** The seller's registration as configured at issue; empty is stored as null. */
    @Column(name = "seller_gstin", updatable = false, length = 15)
    private String sellerGstin;

    @Column(name = "seller_legal_name", updatable = false, length = 160)
    private String sellerLegalName;

    @Column(name = "seller_address", updatable = false, length = 600)
    private String sellerAddress;

    /** The buyer's billing details at issue; null when they had saved none. */
    @Column(name = "buyer_legal_name", updatable = false, length = 160)
    private String buyerLegalName;

    @Column(name = "buyer_gstin", updatable = false, length = 15)
    private String buyerGstin;

    @Column(name = "buyer_address", updatable = false, length = 600)
    private String buyerAddress;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Invoice() {
    }

    Invoice(UUID orderId, UUID userId, String invoiceNumber, String financialYear, long sequenceNumber,
            Instant issuedAt, String packageCode, String packageName, String currency, long listPricePaise,
            long discountPaise, String couponCode, GstBreakdown gst, Parties parties) {
        this.orderId = orderId;
        this.userId = userId;
        this.invoiceNumber = invoiceNumber;
        this.financialYear = financialYear;
        this.sequenceNumber = sequenceNumber;
        this.issuedAt = issuedAt;
        this.packageCode = packageCode;
        this.packageName = packageName;
        this.currency = currency;
        this.listPricePaise = listPricePaise;
        this.discountPaise = discountPaise;
        this.couponCode = couponCode;
        this.totalPaise = gst.totalPaise();
        this.taxablePaise = gst.taxablePaise();
        this.cgstPaise = gst.cgstPaise();
        this.sgstPaise = gst.sgstPaise();
        this.igstPaise = gst.igstPaise();
        this.gstRatePercent = (short) gst.ratePercent();
        this.supplyType = gst.supplyType();
        this.sellerState = GstStates.name(parties.sellerStateCode());
        this.placeOfSupply = GstStates.name(parties.placeOfSupplyCode());
        this.sellerStateCode = parties.sellerStateCode();
        this.placeOfSupplyCode = parties.placeOfSupplyCode();
        this.sellerGstin = blankToNull(parties.sellerGstin());
        this.sellerLegalName = blankToNull(parties.sellerLegalName());
        this.sellerAddress = blankToNull(parties.sellerAddress());
        this.buyerLegalName = parties.buyerLegalName();
        this.buyerGstin = parties.buyerGstin();
        this.buyerAddress = parties.buyerAddress();
        this.createdAt = issuedAt;
    }

    /**
     * Who the invoice is between, as copied at issue.
     *
     * @param sellerStateCode   the seller's GST state code
     * @param placeOfSupplyCode the buyer's GST state code: from their billing
     *                          details, else the state given at checkout, else
     *                          the seller's
     * @param buyerLegalName    null when the buyer saved no billing details
     * @param buyerGstin        null when unregistered
     * @param buyerAddress      one line: address, city, state, PIN
     */
    record Parties(String sellerStateCode, String placeOfSupplyCode, String sellerGstin, String sellerLegalName,
            String sellerAddress, String buyerLegalName, String buyerGstin, String buyerAddress) {
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getInvoiceNumber() {
        return invoiceNumber;
    }

    public String getFinancialYear() {
        return financialYear;
    }

    public long getSequenceNumber() {
        return sequenceNumber;
    }

    public Instant getIssuedAt() {
        return issuedAt;
    }

    public String getPackageCode() {
        return packageCode;
    }

    public String getPackageName() {
        return packageName;
    }

    public String getCurrency() {
        return currency;
    }

    public long getListPricePaise() {
        return listPricePaise;
    }

    public long getDiscountPaise() {
        return discountPaise;
    }

    public String getCouponCode() {
        return couponCode;
    }

    public long getTotalPaise() {
        return totalPaise;
    }

    public long getTaxablePaise() {
        return taxablePaise;
    }

    public long getCgstPaise() {
        return cgstPaise;
    }

    public long getSgstPaise() {
        return sgstPaise;
    }

    public long getIgstPaise() {
        return igstPaise;
    }

    public short getGstRatePercent() {
        return gstRatePercent;
    }

    public GstBreakdown.SupplyType getSupplyType() {
        return supplyType;
    }

    public String getSellerState() {
        return sellerState;
    }

    public String getPlaceOfSupply() {
        return placeOfSupply;
    }

    public String getPlaceOfSupplyCode() {
        return placeOfSupplyCode;
    }

    public String getSellerStateCode() {
        return sellerStateCode;
    }

    public String getSellerGstin() {
        return sellerGstin;
    }

    public String getSellerLegalName() {
        return sellerLegalName;
    }

    public String getSellerAddress() {
        return sellerAddress;
    }

    public String getBuyerLegalName() {
        return buyerLegalName;
    }

    public String getBuyerGstin() {
        return buyerGstin;
    }

    public String getBuyerAddress() {
        return buyerAddress;
    }
}
