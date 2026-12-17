package com.nivas.billing.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nivas.analytics.MeasurementProtocolSender;
import com.nivas.billing.InvalidParameterException;
import com.nivas.billing.OrderPlacements;
import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.billing.domain.OrderStatus;
import com.nivas.billing.domain.PackageType;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.domain.Subscription;
import com.nivas.billing.invoice.GstBreakdown;
import com.nivas.billing.invoice.GstStates;
import com.nivas.billing.invoice.Invoice;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class BillingDtos {

    private BillingDtos() {
    }

    /**
     * A package as the pricing page shows it.
     *
     * <p>Carries both paise and rupees: the former is what any further API call
     * uses, the latter is for display. Formatting money in the client from a
     * minor-unit integer is a reliable source of off-by-100 bugs.
     */
    public record PackageResponse(
            UUID id,
            String code,
            String name,
            String description,
            PackageType packageType,
            long pricePaise,
            BigDecimal priceRupees,
            String currency,
            int durationDays,
            Integer listingQuota,
            boolean autoVerify,
            Map<String, Short> slotsPerSurface,
            /** Null unless the request named a scope or a listing — inventory is per scope. */
            Map<String, Integer> freeSlots,
            /**
             * Whether the {@code listingId} the request named can be promoted with
             * this package (BE2-20); true without a listing.
             */
            boolean eligible,
            /** {@code listing_not_active}, {@code not_your_listing} or {@code sold_out}; null when eligible. */
            String ineligibleReason,
            /** Per surface, where the named listing would appear and how many slots are free; null without one. */
            @JsonInclude(JsonInclude.Include.NON_NULL) List<PreviewSurface> preview) {

        public static PackageResponse from(SalesPackage salesPackage, Map<String, Integer> freeSlots) {
            return from(salesPackage, freeSlots, true, null, null);
        }

        public static PackageResponse from(SalesPackage salesPackage, Map<String, Integer> freeSlots,
                boolean eligible, String ineligibleReason, List<PreviewSurface> preview) {
            return new PackageResponse(
                    salesPackage.getId(),
                    salesPackage.getCode(),
                    salesPackage.getName(),
                    salesPackage.getDescription(),
                    salesPackage.getPackageType(),
                    salesPackage.getPricePaise(),
                    salesPackage.priceInRupees(),
                    salesPackage.getCurrency(),
                    salesPackage.getDurationDays(),
                    salesPackage.getListingQuota(),
                    salesPackage.isAutoVerify(),
                    salesPackage.getSlotsPerSurface().entrySet().stream()
                            .collect(java.util.stream.Collectors.toMap(
                                    entry -> entry.getKey().name(), Map.Entry::getValue)),
                    freeSlots, eligible, ineligibleReason, preview);
        }
    }

    /**
     * One surface of a package for one listing (§3.14): the scope it would be
     * booked in, the slots free there for the package's dates, and a sentence
     * naming the listing's BHK, locality and city.
     */
    public record PreviewSurface(String surface, String scopeKey, String scopeName, int capacity, int freeSlots,
            String text) {
    }

    /**
     * {@code POST /checkout} (§3.14). {@code listingId} is canonical (DEC-62);
     * {@code propertyId} is read as a deprecated alias until FE2-13 ships, and
     * both present and different is 400 {@code invalid_parameter}. There is no
     * scope or city field: the scope always comes from the listing replica
     * (DEC-61), and one sent anyway is ignored like any unknown field.
     */
    /** {@code analytics} on a checkout: {@code {gaClientId}}. */
    public record CheckoutAnalytics(String gaClientId) {
    }

    public record CheckoutRequest(
            @NotBlank @Size(max = 48) String packageCode,
            /** Required for BOOST and AUDIENCE_MAXIMIZER; ignored otherwise. */
            UUID listingId,
            /** Deprecated alias of {@code listingId} (DEC-62). */
            @Deprecated UUID propertyId,
            /** Optional discount code. */
            @Size(max = 32) String couponCode,
            /**
             * The buyer's state, for GST place of supply. Omitted means the
             * seller's own state, which is CGST + SGST.
             */
            @Size(max = 80) String buyerState,
            /**
             * Optional: GA's client id, sent by the web only when the buyer
             * consented to analytics (BE2-26). One not shaped like GA's is
             * ignored, not refused.
             */
            CheckoutAnalytics analytics) {

        public static CheckoutRequest of(String packageCode, UUID listingId, String couponCode, String buyerState) {
            return new CheckoutRequest(packageCode, listingId, null, couponCode, buyerState, null);
        }

        /** The consented GA client id, if one of GA's shape was sent. */
        public String gaClientId() {
            return analytics == null ? null : MeasurementProtocolSender.acceptableClientId(analytics.gaClientId());
        }

        /** The listing to promote, from whichever field carried it. */
        @SuppressWarnings("deprecation")
        public UUID listing() {
            if (listingId != null && propertyId != null && !listingId.equals(propertyId)) {
                throw new InvalidParameterException("listingId and propertyId name different listings; "
                        + "send listingId only");
            }
            return listingId != null ? listingId : propertyId;
        }
    }

    /**
     * Everything the client needs to open the provider's checkout (§3.14).
     *
     * <p>{@code gateway} is the contract's block; the flat fields before
     * BE2-19 ({@code gatewayOrderId}, {@code publicKey}, {@code amountPaise})
     * are kept so existing clients still work. The key id is publishable; the
     * secrets never leave the server, and no card detail ever reaches it.
     */
    public record CheckoutResponse(
            UUID orderId,
            OrderStatus status,
            BigDecimal amount,
            String currency,
            Instant expiresAt,
            Gateway gateway,
            String gatewayOrderId,
            String publicKey,
            long amountPaise,
            String packageCode,
            String packageName,
            long listPricePaise,
            long discountPaise,
            String couponCode,
            /** The listing promoted; null for a listing pack. */
            UUID listingId,
            /** What was booked, from the listing replica (DEC-61); null for a listing pack. */
            String scopeKey,
            String scopeName) {

        public static CheckoutResponse of(PaymentOrder order, String gatewayName, String keyId,
                OrderPlacements.BookedScope scope) {
            return new CheckoutResponse(
                    order.getId(),
                    order.getStatus(),
                    BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2),
                    order.getCurrency(),
                    order.getExpiresAt(),
                    new Gateway(gatewayName, keyId, order.getGatewayOrderId(), order.getAmountPaise(),
                            order.getCurrency()),
                    order.getGatewayOrderId(),
                    keyId,
                    order.getAmountPaise(),
                    order.getSalesPackage().getCode(),
                    order.getSalesPackage().getName(),
                    order.getListPricePaise(),
                    order.getDiscountPaise(),
                    order.getCouponCode(),
                    order.getPropertyId(),
                    scope.key(),
                    scope.name());
        }
    }

    /** What the web opens the provider's checkout with (§3.14 {@code gateway}). */
    public record Gateway(String name, String keyId, String gatewayOrderId, long amountPaise, String currency) {
    }

    /** {@code POST /orders/{id}/confirm}: what the provider's checkout handed back to the browser. */
    public record ConfirmRequest(
            @NotBlank @Size(max = 120) String gatewayOrderId,
            @NotBlank @Size(max = 120) String gatewayPaymentId,
            @NotBlank @Size(max = 128) String signature) {
    }

    /** The answer of confirm and cancel: where the order is now. */
    public record OrderStatusResponse(OrderStatus status) {
    }

    public record OrderResponse(
            UUID id,
            String packageCode,
            String packageName,
            OrderStatus status,
            long amountPaise,
            BigDecimal amountRupees,
            String currency,
            /** The listing promoted (§3.14 name); null for a listing pack. */
            UUID listingId,
            /** Deprecated: {@code listingId} (DEC-62). */
            UUID propertyId,
            /** What was booked (DEC-61): the scope key, and in words. */
            String scopeKey,
            String scopeName,
            /** Deprecated: {@code scopeKey}. */
            String city,
            String failureReason,
            Instant paidAt,
            Instant createdAt,
            long listPricePaise,
            long discountPaise,
            String couponCode,
            Instant refundedAt,
            /** Unpaid past this, the order expires (BE2-19). */
            Instant expiresAt,
            /** The order this one retried, if any. */
            UUID retryOf,
            /** Only on the single-order read (§3.14): what the order booked, and how each ended. */
            @JsonInclude(JsonInclude.Include.NON_NULL) List<OrderPlacement> placements,
            /** Only on the single-order read: credit notes for days not delivered (BE2-04). */
            @JsonInclude(JsonInclude.Include.NON_NULL) List<CreditNoteService.CreditNote> creditNotes,
            /*
             * Only on the single-order read (BE2-21): the invoice, or null
             * before payment. Optional so that the history list can leave the
             * field out (null) while the single read says "invoice": null
             * (empty) for an unpaid order, as the contract has it.
             */
            @JsonInclude(JsonInclude.Include.NON_NULL) Optional<OrderInvoice> invoice) {

        public static OrderResponse from(PaymentOrder order, OrderPlacements.BookedScope scope) {
            return from(order, scope, null, null, null);
        }

        public static OrderResponse from(PaymentOrder order, OrderPlacements.BookedScope scope,
                List<OrderPlacement> placements, List<CreditNoteService.CreditNote> creditNotes,
                Optional<OrderInvoice> invoice) {
            return new OrderResponse(
                    order.getId(),
                    order.getSalesPackage().getCode(),
                    order.getSalesPackage().getName(),
                    order.getStatus(),
                    order.getAmountPaise(),
                    BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2),
                    order.getCurrency(),
                    order.getPropertyId(),
                    order.getPropertyId(),
                    scope.key(),
                    scope.name(),
                    order.getCity(),
                    order.getFailureReason(),
                    order.getPaidAt(),
                    order.getCreatedAt(),
                    order.getListPricePaise(),
                    order.getDiscountPaise(),
                    order.getCouponCode(),
                    order.getRefundedAt(),
                    order.getExpiresAt(),
                    order.getRetryOf(),
                    placements,
                    creditNotes,
                    invoice);
        }
    }

    /**
     * One booked slot on the order page (§3.14). {@code status} is LIVE (booked
     * and running or still to start), ENDED, RELEASED (ended early on
     * {@code releasedOn}: the listing closed, an admin cancelled it or the buyer
     * ended it) or MOVED (to another listing on {@code movedOn}; the slot goes on
     * in the placement whose {@code movedFrom} is this one, BE2-20).
     * {@code endsOn} is the booked end; {@code listingId} the listing it promotes.
     */
    public record OrderPlacement(UUID placementId, UUID listingId, String surface, String scopeKey,
            String scopeName, LocalDate startsOn, LocalDate endsOn, String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate releasedOn,
            @JsonInclude(JsonInclude.Include.NON_NULL) String releaseReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate movedOn,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID movedFrom,
            /** The first held day while the listing is held for review (DEC-96); null otherwise. */
            LocalDate pausedFrom) {
    }

    /**
     * A tax invoice. Paise are authoritative; rupees are for display, for the
     * same reason as on {@link PackageResponse}. Prices are GST-inclusive, so
     * {@code taxable + cgst + sgst + igst == total} to the paisa.
     */
    public record InvoiceResponse(
            String invoiceNumber,
            String financialYear,
            Instant issuedAt,
            UUID orderId,
            String packageCode,
            String packageName,
            String currency,
            long listPricePaise,
            long discountPaise,
            String couponCode,
            long totalPaise,
            BigDecimal totalRupees,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long igstPaise,
            int gstRatePercent,
            String supplyType,
            String sellerState,
            String placeOfSupply,
            /* BE2-21: GST state codes, and both parties as at issue. Null on invoices issued before V11. */
            String sellerStateCode,
            String placeOfSupplyCode,
            /** Null until NIVAS_GSTIN is configured; the PDF then says "GSTIN pending". */
            String sellerGstin,
            String sellerLegalName,
            String sellerAddress,
            /** Null when the buyer had saved no billing details. */
            String buyerLegalName,
            String buyerGstin,
            String buyerAddress) {

        public static InvoiceResponse from(Invoice invoice) {
            return new InvoiceResponse(
                    invoice.getInvoiceNumber(),
                    invoice.getFinancialYear(),
                    invoice.getIssuedAt(),
                    invoice.getOrderId(),
                    invoice.getPackageCode(),
                    invoice.getPackageName(),
                    invoice.getCurrency(),
                    invoice.getListPricePaise(),
                    invoice.getDiscountPaise(),
                    invoice.getCouponCode(),
                    invoice.getTotalPaise(),
                    BigDecimal.valueOf(invoice.getTotalPaise()).movePointLeft(2),
                    invoice.getTaxablePaise(),
                    invoice.getCgstPaise(),
                    invoice.getSgstPaise(),
                    invoice.getIgstPaise(),
                    invoice.getGstRatePercent(),
                    invoice.getSupplyType().name(),
                    invoice.getSellerState(),
                    invoice.getPlaceOfSupply(),
                    invoice.getSellerStateCode(),
                    invoice.getPlaceOfSupplyCode(),
                    invoice.getSellerGstin(),
                    invoice.getSellerLegalName(),
                    invoice.getSellerAddress(),
                    invoice.getBuyerLegalName(),
                    invoice.getBuyerGstin(),
                    invoice.getBuyerAddress());
        }
    }

    /**
     * The invoice block of the single-order read (§3.14, BE2-21): its number,
     * the buyer's GSTIN, the place of supply ("29-Karnataka") and one line per
     * tax charged, CGST and SGST or IGST. Read from the issued invoice, so it
     * never changes.
     */
    public record OrderInvoice(String number, String gstin, String placeOfSupply, List<TaxLine> taxLines,
            String pdfUrl) {

        public static OrderInvoice from(Invoice invoice) {
            String code = invoice.getPlaceOfSupplyCode() != null ? invoice.getPlaceOfSupplyCode()
                    : GstStates.codeOf(invoice.getPlaceOfSupply()).orElse(null);
            String placeOfSupply = code == null ? invoice.getPlaceOfSupply() : code + "-" + GstStates.name(code);
            BigDecimal rate = BigDecimal.valueOf(invoice.getGstRatePercent());
            List<TaxLine> lines = invoice.getSupplyType() == GstBreakdown.SupplyType.INTRA
                    ? List.of(TaxLine.of("CGST", rate.divide(BigDecimal.TWO), invoice.getCgstPaise()),
                            TaxLine.of("SGST", rate.divide(BigDecimal.TWO), invoice.getSgstPaise()))
                    : List.of(TaxLine.of("IGST", rate, invoice.getIgstPaise()));
            return new OrderInvoice(invoice.getInvoiceNumber(), invoice.getBuyerGstin(), placeOfSupply, lines,
                    "/api/v1/orders/" + invoice.getOrderId() + "/invoice.pdf");
        }
    }

    /** One tax on an invoice: {@code rate} in percent, {@code amount} in rupees. */
    public record TaxLine(String name, BigDecimal rate, BigDecimal amount, long amountPaise) {

        static TaxLine of(String name, BigDecimal rate, long paise) {
            return new TaxLine(name, rate, BigDecimal.valueOf(paise).movePointLeft(2), paise);
        }
    }

    /** The "what am I on, and how much of it have I used" panel. */
    public record EntitlementsResponse(
            String packageCode,
            String packageName,
            Instant expiresAt,
            int listingsAllowed,
            long listingsUsed,
            long listingsRemaining,
            boolean autoVerify) {

        public static EntitlementsResponse from(Subscription subscription, long used, long remaining) {
            SalesPackage salesPackage = subscription.getSalesPackage();
            return new EntitlementsResponse(
                    salesPackage.getCode(),
                    salesPackage.getName(),
                    subscription.getExpiresAt(),
                    subscription.listingQuota(),
                    used,
                    remaining,
                    salesPackage.isAutoVerify());
        }
    }
}
