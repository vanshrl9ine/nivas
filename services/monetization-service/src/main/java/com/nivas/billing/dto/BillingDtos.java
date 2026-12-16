package com.nivas.billing.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.billing.domain.OrderStatus;
import com.nivas.billing.domain.PackageType;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.domain.Subscription;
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
            /** Null unless the request named a city — inventory is per city. */
            Map<String, Integer> freeSlots) {

        public static PackageResponse from(SalesPackage salesPackage, Map<String, Integer> freeSlots) {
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
                    freeSlots);
        }
    }

    public record CheckoutRequest(
            @NotBlank @Size(max = 48) String packageCode,
            /** Required for BOOST and AUDIENCE_MAXIMIZER; ignored otherwise. */
            UUID propertyId,
            /** Ignored: the scope always comes from the listing replica (BE2-14). Kept so old clients still parse. */
            @Size(max = 80) String city,
            /** Optional discount code. */
            @Size(max = 32) String couponCode,
            /**
             * The buyer's state, for GST place of supply. Omitted means the
             * seller's own state, which is CGST + SGST.
             */
            @Size(max = 80) String buyerState) {

        /** The monolith's shape, still used by clients that know nothing of coupons. */
        public CheckoutRequest(String packageCode, UUID propertyId, String city) {
            this(packageCode, propertyId, city, null, null);
        }
    }

    /**
     * Everything the client needs to open the provider's checkout.
     *
     * <p>{@code publicKey} is the publishable key, safe to expose. The secret
     * never leaves the server, and no card detail ever reaches it.
     */
    public record CheckoutResponse(
            UUID orderId,
            String gatewayOrderId,
            String publicKey,
            long amountPaise,
            String currency,
            String packageCode,
            String packageName,
            long listPricePaise,
            long discountPaise,
            String couponCode) {
    }

    public record OrderResponse(
            UUID id,
            String packageCode,
            String packageName,
            OrderStatus status,
            long amountPaise,
            BigDecimal amountRupees,
            String currency,
            UUID propertyId,
            String city,
            String failureReason,
            Instant paidAt,
            Instant createdAt,
            long listPricePaise,
            long discountPaise,
            String couponCode,
            Instant refundedAt,
            /** Only on the single-order read (§3.14): what the order booked, and how each ended. */
            @JsonInclude(JsonInclude.Include.NON_NULL) List<OrderPlacement> placements,
            /** Only on the single-order read: credit notes for days not delivered (BE2-04). */
            @JsonInclude(JsonInclude.Include.NON_NULL) List<CreditNoteService.CreditNote> creditNotes) {

        public static OrderResponse from(PaymentOrder order) {
            return from(order, null, null);
        }

        public static OrderResponse from(PaymentOrder order, List<OrderPlacement> placements,
                List<CreditNoteService.CreditNote> creditNotes) {
            return new OrderResponse(
                    order.getId(),
                    order.getSalesPackage().getCode(),
                    order.getSalesPackage().getName(),
                    order.getStatus(),
                    order.getAmountPaise(),
                    BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2),
                    order.getCurrency(),
                    order.getPropertyId(),
                    order.getCity(),
                    order.getFailureReason(),
                    order.getPaidAt(),
                    order.getCreatedAt(),
                    order.getListPricePaise(),
                    order.getDiscountPaise(),
                    order.getCouponCode(),
                    order.getRefundedAt(),
                    placements,
                    creditNotes);
        }
    }

    /**
     * One booked slot on the order page (§3.14). {@code status} is LIVE (booked
     * and running or still to start), ENDED, or RELEASED (ended early on
     * {@code releasedOn}: the listing closed or an admin cancelled it).
     * {@code endsOn} is the booked end.
     */
    public record OrderPlacement(UUID placementId, String surface, String scopeKey, String scopeName,
            LocalDate startsOn, LocalDate endsOn, String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate releasedOn,
            @JsonInclude(JsonInclude.Include.NON_NULL) String releaseReason) {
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
            String placeOfSupply) {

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
                    invoice.getPlaceOfSupply());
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
