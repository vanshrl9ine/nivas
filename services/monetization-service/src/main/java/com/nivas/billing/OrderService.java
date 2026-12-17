package com.nivas.billing;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.analytics.MeasurementProtocolSender;
import com.nivas.billing.domain.OrderStatus;
import com.nivas.billing.domain.PackageType;
import com.nivas.billing.domain.PaymentEvent;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.dto.BillingDtos.CheckoutAnalytics;
import com.nivas.billing.dto.BillingDtos.CheckoutRequest;
import com.nivas.billing.dto.BillingDtos.CheckoutResponse;
import com.nivas.billing.dto.BillingDtos.OrderResponse;
import com.nivas.billing.coupon.CouponService;
import com.nivas.billing.dto.BillingDtos.InvoiceResponse;
import com.nivas.billing.dto.BillingDtos.OrderInvoice;
import com.nivas.billing.gateway.PaymentGateway;
import com.nivas.billing.dto.BillingDtos.ConfirmRequest;
import com.nivas.billing.dto.BillingDtos.OrderStatusResponse;
import com.nivas.config.PaymentProperties;
import com.nivas.billing.invoice.GstStates;
import com.nivas.billing.invoice.Invoice;
import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.billing.webhook.RejectedWebhookLimiter;
import com.nivas.billing.invoice.InvoiceRepository;
import com.nivas.billing.invoice.InvoiceService;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.OrderPaid;
import com.nivas.contracts.events.Topics;
import com.nivas.listingref.ListingLookup;
import com.nivas.listingref.ListingRef;
import com.nivas.messaging.OutboxRecorder;
import com.nivas.placement.PlacementService;
import com.nivas.placement.domain.Surface;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Money changing hands.
 *
 * <p>Two rules shape everything here.
 *
 * <p>First, <b>fulfilment is driven by the webhook, never by the client</b>. The
 * browser's "payment succeeded" callback is a hint that the user should be shown
 * a success page; it is not evidence. Anyone can POST it. Only a signed webhook
 * from the provider grants anything.
 *
 * <p>Second, <b>webhook delivery is at-least-once</b>. Every path here has to be
 * safe to run twice, and the guarantee is a unique constraint rather than a
 * check — two concurrent redeliveries would both pass any check we wrote.
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderPlacements orderPlacements;
    private final CreditNoteService creditNotes;
    private final RejectedWebhookLimiter rejectedWebhooks;
    private final JdbcClient jdbc;
    private final PaymentProperties payments;

    /** Placement periods are calendar dates in India, whatever the server's zone. */
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    private final PaymentOrderRepository orderRepository;
    private final PaymentEventRecorder eventRecorder;
    private final ListingLookup listings;
    private final PaymentGateway gateway;
    private final BillingService billingService;
    private final PlacementService placementService;
    private final CouponService couponService;
    private final InvoiceService invoiceService;
    private final InvoiceRepository invoiceRepository;
    private final MeasurementProtocolSender measurementProtocol;
    private final OutboxRecorder outbox;
    private final SaleGate saleGate;
    private final Clock clock;

    private final Counter paidCounter;
    private final Counter replayedCounter;
    private final Counter rejectedCounter;
    private final Counter refundedCounter;

    public OrderService(PaymentOrderRepository orderRepository, PaymentEventRecorder eventRecorder,
            ListingLookup listings, PaymentGateway gateway, BillingService billingService,
            PlacementService placementService, CouponService couponService, InvoiceService invoiceService,
            InvoiceRepository invoiceRepository, OutboxRecorder outbox, SaleGate saleGate, Clock clock,
            MeterRegistry meterRegistry, OrderPlacements orderPlacements, CreditNoteService creditNotes,
            RejectedWebhookLimiter rejectedWebhooks, JdbcClient jdbc, PaymentProperties payments,
            MeasurementProtocolSender measurementProtocol) {
        this.jdbc = jdbc;
        this.measurementProtocol = measurementProtocol;
        this.payments = payments;
        this.orderPlacements = orderPlacements;
        this.creditNotes = creditNotes;
        this.rejectedWebhooks = rejectedWebhooks;
        this.orderRepository = orderRepository;
        this.eventRecorder = eventRecorder;
        this.listings = listings;
        this.gateway = gateway;
        this.billingService = billingService;
        this.placementService = placementService;
        this.couponService = couponService;
        this.invoiceService = invoiceService;
        this.invoiceRepository = invoiceRepository;
        this.outbox = outbox;
        this.saleGate = saleGate;
        this.clock = clock;

        this.paidCounter = Counter.builder("nivas.payments.fulfilled")
                .description("Orders fulfilled from a verified webhook").register(meterRegistry);
        this.replayedCounter = Counter.builder("nivas.payments.replayed")
                .description("Webhooks that were already processed").register(meterRegistry);
        this.rejectedCounter = Counter.builder("nivas.payments.rejected_signature")
                .description("Webhooks rejected for a bad signature").register(meterRegistry);
        this.refundedCounter = Counter.builder("nivas.payments.refunded_undeliverable")
                .description("Paid orders refunded because their inventory sold first").register(meterRegistry);
    }

    // -- checkout ------------------------------------------------------------

    /**
     * Creates an order and registers it with the provider.
     *
     * <p>Availability is checked before taking payment. It is not a guarantee —
     * the slot can go while the buyer is on the checkout page — but charging
     * somebody for inventory that was visibly sold out is a refund and an
     * apology, so it is worth the query.
     */
    @Transactional
    public CheckoutResponse checkout(UUID userId, CheckoutRequest request) {
        return checkout(userId, request, null);
    }

    /**
     * @param idempotencyKey the buyer's {@code Idempotency-Key}, or null. The
     *                       same key answers the same order (BE2-08): checkouts
     *                       with one key queue on an advisory lock, and every
     *                       one after the first finds the order the first made.
     *                       The same key for a different package or listing is
     *                       409 {@code idempotency_key_reused}.
     */
    @Transactional
    public CheckoutResponse checkout(UUID userId, CheckoutRequest request, String idempotencyKey) {
        return checkout(userId, request, idempotencyKey, null);
    }

    private CheckoutResponse checkout(UUID userId, CheckoutRequest request, String idempotencyKey, UUID retryOf) {
        String key = idempotencyKey(idempotencyKey);
        if (key != null) {
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                    .param("key", "checkout:" + userId + ":" + key)
                    .query((rs, row) -> 1).list();
            Optional<PaymentOrder> earlier = orderRepository.findByUserIdAndIdempotencyKey(userId, key);
            if (earlier.isPresent()) {
                return replay(earlier.get(), request);
            }
        }
        SalesPackage salesPackage = billingService.requirePackage(request.packageCode());

        // Before anything else: a package whose surface is not delivered, or a
        // priced one while paid plans are off, is not for sale at all, whoever
        // asks and for whichever listing (PL-10, DEC-04).
        saleGate.requireBuyable(salesPackage);

        if (salesPackage.isFree()) {
            throw new BadRequestException(
                    "The free plan does not need paying for. It is granted automatically.");
        }

        billingService.requireFitsCurrentListings(userId, salesPackage);

        UUID propertyId = null;
        String scope = null;

        if (salesPackage.getPackageType() != PackageType.LISTING) {
            ListingRef listing = requireOwnedListing(request.listing(), userId);
            propertyId = listing.getId();
            scope = requireScopeFor(salesPackage, listing);
            assertInventoryAvailable(salesPackage, scope);
        }

        String buyerState = request.buyerState() == null || request.buyerState().isBlank()
                ? null : request.buyerState().trim();
        // The place of supply is a GST state code on the invoice (BE2-21), so a
        // state that is not one would only fail later, at payment.
        if (buyerState != null && GstStates.codeOf(buyerState).isEmpty()) {
            throw new InvalidParameterException("buyerState must be an Indian state or its GST state code");
        }

        // Flushed at once: a coupon redemption row references the order by
        // foreign key, and is written with plain SQL that Hibernate's deferred
        // insert would otherwise not have reached yet.
        PaymentOrder newOrder = new PaymentOrder(userId, salesPackage, propertyId, scope, gateway.name(), buyerState);
        newOrder.useIdempotencyKey(key);
        newOrder.expiresAt(clock.instant().plus(payments.orderTtl()));
        newOrder.retries(retryOf);
        newOrder.useGaClientId(request.gaClientId());
        PaymentOrder order = orderRepository.saveAndFlush(newOrder);

        if (request.couponCode() != null && !request.couponCode().isBlank()) {
            var redemption = couponService.redeem(request.couponCode(), userId, salesPackage.getCode(),
                    order.getListPricePaise(), order.getId());
            order.applyDiscount(redemption.couponId(), redemption.code(), redemption.discountPaise());
        }

        // Registered with the provider last, so a sold-out slot or a used-up
        // coupon never leaves an order behind at the gateway.
        // If the provider cannot be reached the whole checkout rolls back,
        // coupon use included, and the buyer is told to try again.
        PaymentGateway.GatewayOrder gatewayOrder;
        try {
            gatewayOrder = gateway.createOrder(
                    order.getId().toString(),
                    order.getAmountPaise(),
                    order.getCurrency(),
                    salesPackage.getName());
        } catch (RuntimeException ex) {
            log.warn("Could not create the {} order for {}: {}", gateway.name(), order.getId(), ex.getMessage());
            throw new ServiceUnavailableException(
                    "Payments are unavailable right now. Nothing was charged; please try again in a minute.");
        }

        order.attachGatewayOrder(gatewayOrder.gatewayOrderId());
        orderRepository.save(order);

        log.info("Checkout started: order {} for {} by user {}{}", order.getId(), salesPackage.getCode(), userId,
                order.getCouponCode() == null ? "" : " with coupon " + order.getCouponCode());

        return CheckoutResponse.of(order, gateway.name(), gatewayOrder.publicKey(), orderPlacements.scopeOf(order));
    }

    /** The order an earlier checkout with the same key made, answered the same way. */
    private CheckoutResponse replay(PaymentOrder order, CheckoutRequest request) {
        boolean samePackage = order.getSalesPackage().getCode().equals(request.packageCode());
        boolean sameListing = java.util.Objects.equals(order.getPropertyId(), request.listing());
        if (!samePackage || !sameListing) {
            throw new BillingConflictException(BillingConflictException.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was already used for a different checkout");
        }
        return CheckoutResponse.of(order, gateway.name(), gateway.publicKey(), orderPlacements.scopeOf(order));
    }

    private static final java.util.regex.Pattern IDEMPOTENCY_KEY = java.util.regex.Pattern.compile("[A-Za-z0-9_.:-]{1,80}");

    private static String idempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new BadRequestException("Idempotency-Key is 1 to 80 letters, digits or . _ : -");
        }
        return key;
    }

    /**
     * Ownership comes from the listing replica, not from a join: the listing
     * lives in another service. Promoting a listing nobody can see would be
     * selling a slot that renders nothing, so it must be live as well.
     */
    private ListingRef requireOwnedListing(UUID propertyId, UUID userId) {
        if (propertyId == null) {
            throw new BadRequestException("This package promotes a listing, so it needs a listingId");
        }
        // Both refusals are 400 listing_not_eligible (§3.14, BE2-20): the web
        // shows the same "pick another listing" either way.
        ListingRef listing = listings.find(propertyId)
                .filter(ref -> ref.getOwnerId().equals(userId))
                .orElseThrow(() -> new ListingNotEligibleException("You can only promote your own listings"));
        if (!listing.isActive()) {
            throw new ListingNotEligibleException("Only a live listing can be promoted; this one is "
                    + listing.getStatus());
        }
        return listing;
    }

    /**
     * Scoped surfaces need a key, and it is always the listing's own city slug,
     * or for locality inventory the listing's own global locality slug
     * ({@code bengaluru-koramangala}), both read from the listing replica
     * (BE2-14, T-05). Selling a locality slot keyed by a city would book a
     * partition nobody ever reads.
     *
     * <p>The request has no scope field (DEC-61): a city or scope a client
     * sends anyway is ignored like any unknown field, never trusted and never
     * answered with 400. Taken from the client, a seller could promote a
     * listing on another city's home page, or pay for inventory in a city that
     * does not exist (API-8). The responses show the booked scope.
     */
    private String requireScopeFor(SalesPackage salesPackage, ListingRef listing) {
        boolean needsScope = salesPackage.getSlotsPerSurface().keySet().stream()
                .anyMatch(Surface::isScoped);
        if (!needsScope) {
            return null;
        }
        boolean locality = salesPackage.getSlotsPerSurface().keySet().stream()
                .anyMatch(surface -> surface.getScopeType() == Surface.ScopeType.LOCALITY);
        String own = locality ? listing.getLocalitySlug() : listing.getCitySlug();
        if (own == null || own.isBlank()) {
            throw new BadRequestException(locality
                    ? "This package promotes a listing in its locality, and this listing has none"
                    : "This package needs a city");
        }
        return own;
    }

    private void assertInventoryAvailable(SalesPackage salesPackage, String city) {
        LocalDate from = LocalDate.ofInstant(clock.instant(), INDIA);
        LocalDate to = from.plusDays(salesPackage.getDurationDays());

        salesPackage.getSlotsPerSurface().forEach((surface, wanted) -> {
            var availability = placementService.availability(surface, city, from, to);
            if (availability.freeCount() < wanted) {
                throw new BillingConflictException(BillingConflictException.SOLD_OUT,
                        ("%s is not available for those dates — %d of %d slots free on %s. "
                                + "Try a later start date.")
                                .formatted(salesPackage.getName(), availability.freeCount(), wanted, surface));
            }
        });
    }

    // -- webhook -------------------------------------------------------------

    /** What a webhook delivery came to. */
    public enum WebhookOutcome {
        /** The signature did not verify: kept as hashes only, nothing believed. */
        REJECTED,
        /** An event type nothing here acts on. */
        IGNORED,
        /** The event id was already processed. */
        REPLAYED,
        /** This delivery fulfilled the order. */
        FULFILLED,
        /** Verified and recorded, but nothing was fulfilled (a failure, a refund, a mismatch). */
        NOT_FULFILLED
    }

    /**
     * Handles a provider webhook.
     *
     * <p>Order of operations is deliberate: verify, record, then act. A
     * delivery whose signature fails is written down as hashes (BE2-08), and
     * only a verified delivery claims its event id, so a forged one can never
     * make the genuine one look like a replay.
     *
     * @param headers  the request's headers: the gateway's signature header and,
     *                 for Razorpay, {@code X-Razorpay-Event-Id}
     * @param clientIp the sending address, to count a bad signature against
     *                 (BE2-08); null when not known
     */
    @Transactional
    public WebhookOutcome handleWebhook(String rawBody, HttpHeaders headers, String clientIp) {
        String signature = headers.getFirst(gateway.signatureHeader());
        if (!gateway.verifyWebhookSignature(rawBody, signature)) {
            rejectedCounter.increment();
            rejectedWebhooks.rejected(clientIp);
            eventRecorder.recordRejected(gateway.name(), rawBody, signature);
            log.warn("Rejected a webhook with an invalid signature");
            return WebhookOutcome.REJECTED;
        }

        Optional<PaymentGateway.WebhookEvent> parsed = gateway.parseWebhook(rawBody, headers);
        if (parsed.isEmpty()) {
            // Providers send far more event types than any application acts on.
            log.debug("Ignoring a webhook we do not act on");
            return WebhookOutcome.IGNORED;
        }
        PaymentGateway.WebhookEvent event = parsed.get();

        // Claimed in this transaction (B2-W2-2): if applying it fails, the claim
        // rolls back with it and the provider's redelivery is processed.
        Optional<PaymentEvent> recorded = eventRecorder.recordIfNew(
                gateway.name(), event.eventId(), event.eventType(), rawBody);
        if (recorded.isEmpty()) {
            replayedCounter.increment();
            log.info("Webhook {} already processed; ignoring the replay", event.eventId());
            return WebhookOutcome.REPLAYED;
        }
        return apply(recorded.get(), event) ? WebhookOutcome.FULFILLED : WebhookOutcome.NOT_FULFILLED;
    }

    /**
     * Acts on one verified, recorded provider event: from a webhook, or from
     * reconciliation asking the provider directly. Safe to repeat: PAID is
     * entered once, whatever the event id.
     *
     * @return whether this call fulfilled the order
     */
    private boolean apply(PaymentEvent record, PaymentGateway.WebhookEvent event) {
        PaymentOrder order = orderRepository
                .findByGatewayAndGatewayOrderId(gateway.name(), event.gatewayOrderId())
                .orElse(null);

        if (order == null) {
            record.markFailed("No order for gateway order id " + event.gatewayOrderId());
            eventRecorder.save(record);
            log.warn("Webhook referenced unknown gateway order {}", event.gatewayOrderId());
            return false;
        }

        if (!event.paid()) {
            if (order.markFailed(event.failureReason())) {
                // Slots go back on sale. The coupon use stays with the order:
                // a declined attempt can be followed by a capture on the same
                // provider order at the discounted price (B2-W2-3). It goes
                // back when the order expires, is cancelled or is retried.
                placementService.cancelForOrder(order.getId());
            }
            orderRepository.save(order);
            record.markProcessed(order.getId());
            eventRecorder.save(record);
            return false;
        }

        // What was captured must be what the order costs, in its currency
        // (BE2-08). A mismatch is not fulfilled; it needs a person.
        if (!capturedAsOrdered(event, order)) {
            if (order.getStatus() != OrderStatus.PAID && order.markFailed("amount_mismatch")) {
                // As for a decline, the coupon use stays until the order is closed (B2-W2-3).
                placementService.cancelForOrder(order.getId());
            }
            orderRepository.save(order);
            record.markFailed("Captured " + event.amountPaise() + " " + event.currency() + " for an order of "
                    + order.getAmountPaise() + " " + order.getCurrency());
            eventRecorder.save(record);
            log.error("ALERT payment mismatch: webhook {} captured payment {} of {} {} for order {} of {} {}; "
                    + "not fulfilled, needs manual review", event.eventId(), event.gatewayPaymentId(),
                    event.amountPaise(), event.currency(), order.getId(), order.getAmountPaise(),
                    order.getCurrency());
            return false;
        }

        // Money for an order the buyer can no longer have: it expired or was
        // cancelled before the capture arrived. It goes back in full,
        // automatically (tech-design §A5.3).
        if (order.getStatus() == OrderStatus.EXPIRED || order.getStatus() == OrderStatus.CANCELLED) {
            OrderStatus was = order.getStatus();
            order.markLateCapture(event.gatewayPaymentId());
            owesRefund(order, "late_capture");
            orderRepository.save(order);
            record.markProcessed(order.getId());
            eventRecorder.save(record);
            log.warn("Order {} was {} when payment {} was captured; refunding", order.getId(), was,
                    event.gatewayPaymentId());
            return false;
        }

        // A capture for an order that has already been refunded (or is being)
        // cannot be honoured by fulfilling it. Answering 4xx would only make
        // the provider retry an event that will never apply, so it is written
        // down where an operator will see it, and acknowledged.
        if (order.getStatus() != OrderStatus.PAID && !order.getStatus().canTransitionTo(OrderStatus.PAID)) {
            record.markFailed("Capture for a " + order.getStatus() + " order needs manual review");
            eventRecorder.save(record);
            log.error("Webhook {} captured payment {} for order {}, which is {}; needs manual review",
                    event.eventId(), event.gatewayPaymentId(), order.getId(), order.getStatus());
            return false;
        }

        // markPaid returns false when the order was already paid — a different
        // event id for the same payment, which the event-level check cannot see.
        // A FAILED order (a declined attempt, then a successful one on the same
        // provider order) is paid and fulfilled like any other. One the buyer
        // has retried is CANCELLED by then and took the late-capture branch
        // above (B2-W2-1).
        if (!order.markPaid(event.gatewayPaymentId(), clock.instant())) {
            replayedCounter.increment();
            record.markProcessed(order.getId());
            eventRecorder.save(record);
            log.info("Order {} was already paid; not fulfilling twice", order.getId());
            return false;
        }

        // The listing may have closed (taken down, paused, sold) between
        // checkout and capture. Read under a share lock, so a snapshot that
        // closes it now waits for this booking and then releases it.
        if (order.getPropertyId() != null && !listingStillLive(order.getPropertyId())) {
            order.markRefundDue("listing_closed");
            owesRefund(order, "listing_closed");
            orderRepository.save(order);
            record.markProcessed(order.getId());
            eventRecorder.save(record);
            log.warn("Order {} was paid for listing {}, which is no longer live; refunding", order.getId(),
                    order.getPropertyId());
            return false;
        }

        if (!billingService.fulfil(order)) {
            order.markRefundDue("slot_unavailable");
            owesRefund(order, "slot_unavailable");
            orderRepository.save(order);
            record.markProcessed(order.getId());
            eventRecorder.save(record);
            return false;
        }

        orderRepository.save(order);
        Invoice invoice = invoiceService.issue(order);
        announcePaid(order, invoice);

        record.markProcessed(order.getId());
        eventRecorder.save(record);
        paidCounter.increment();

        log.info("Fulfilled order {} ({} paise) for user {}",
                order.getId(), order.getAmountPaise(), order.getUserId());
        return true;
    }

    /**
     * Whether the listing an order promotes is still ACTIVE in the replica
     * (B2-W2-4). A listing the replica has never seen is taken as live: the
     * checkout found it, from listing-service if not from the replica.
     */
    private boolean listingStillLive(UUID listingId) {
        return jdbc.sql("SELECT status FROM listing_ref WHERE id = :id FOR SHARE")
                .param("id", listingId)
                .query(String.class)
                .optional()
                .map("ACTIVE"::equals)
                .orElse(true);
    }

    /**
     * Whether a capture matches its order. A provider event that states no
     * amount (the local mock's minimal bodies) is taken as the order's; a
     * real provider adapter always states it.
     */
    static boolean capturedAsOrdered(PaymentGateway.WebhookEvent event, PaymentOrder order) {
        boolean amount = event.amountPaise() == null || event.amountPaise() == order.getAmountPaise();
        boolean currency = event.currency() == null || event.currency().equalsIgnoreCase(order.getCurrency());
        return amount && currency;
    }

    /**
     * The buyer has paid for inventory that is gone.
     *
     * <p>Availability is checked at checkout, but nothing holds a slot while the
     * buyer is on the provider's page, so two buyers can both pay for the last
     * one. Holding slots during checkout was rejected: abandoned checkouts would
     * keep scarce inventory off sale, which costs more than the rare refund.
     *
     * <p>The refund is owed from the moment this transaction commits, and is
     * written down before anything is attempted. The provider is then asked
     * straight away; if it cannot be reached the order stays {@code REFUND_DUE}
     * and {@link #retryRefunds()} keeps asking. The buyer hears about it either
     * way, and the coupon use goes back.
     */
    private void owesRefund(PaymentOrder order, String reason) {
        couponService.release(order.getId());
        refundedCounter.increment();
        log.warn("Order {} was paid but cannot be fulfilled ({}); refunding {} paise",
                order.getId(), reason, order.getAmountPaise());
        tryRefund(order);
    }

    /**
     * Asks the provider for the refund of a REFUND_DUE order. Once confirmed,
     * the buyer is told ({@code billing.refund_issued}, once per order).
     *
     * @return whether the provider confirmed the refund
     */
    private boolean tryRefund(PaymentOrder order) {
        try {
            String refundId = gateway.refund(order.getGatewayPaymentId(), order.getAmountPaise(),
                    order.getId().toString());
            order.markRefunded(refundId, clock.instant());
            log.info("Refunded order {} ({})", order.getId(), refundId);
        } catch (RuntimeException e) {
            log.warn("Refund for order {} not confirmed yet; will retry: {}", order.getId(), e.toString());
            return false;
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("orderId", order.getId().toString());
        params.put("packageName", order.getSalesPackage().getName());
        params.put("amount", BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2).toPlainString());
        params.put("currency", order.getCurrency());
        params.put("reasonCode", order.getFailureReason());
        params.put("reason", refundReason(order.getFailureReason()));
        // The refunded payment's invoice, when it has one (TD ruling, be3 5e331d4):
        // the notice then reads "Refund for invoice …". Today every refund comes
        // before fulfilment, so before an invoice is issued, and the param is left
        // out; the template then says "Refund for your order".
        invoiceRepository.findByOrderId(order.getId())
                .ifPresent(invoice -> params.put("invoiceNumber", invoice.getInvoiceNumber()));
        params.put("url", "/dashboard/orders/" + order.getId());
        params.put("invoicePdfUrl", "/api/v1/orders/" + order.getId() + "/invoice.pdf");
        BuyerNotifications.request(outbox, "order:" + order.getId() + ":refund_issued", "billing.refund_issued",
                order.getUserId(), params);
        return true;
    }

    /** The buyer-facing words for a refund reason code. */
    static String refundReason(String code) {
        return switch (code == null ? "" : code) {
            case "slot_unavailable" -> "The promotion slot was sold while you were paying";
            case "late_capture" -> "Your payment arrived after the order had expired, been cancelled or been "
                    + "tried again";
            case "listing_closed" -> "The listing was no longer live when your payment arrived";
            default -> "Your order could not be completed";
        };
    }

    /**
     * Asks the provider again for every refund still owed. Safe to repeat:
     * the gateway call is idempotent on our order id.
     *
     * @return how many refunds were confirmed by this call
     */
    @Transactional
    public int retryRefunds() {
        List<PaymentOrder> due = orderRepository.findTop50ByStatusOrderByUpdatedAtAsc(OrderStatus.REFUND_DUE);
        int confirmed = 0;
        for (PaymentOrder order : due) {
            if (tryRefund(order)) {
                confirmed++;
            }
        }
        orderRepository.saveAll(due);
        return confirmed;
    }

    /**
     * Tells the rest of the system, in the fulfilment transaction: analytics
     * and notification-service hear {@code billing.order-paid}, and the buyer
     * gets a receipt. Both go through the outbox, so a payment that rolls back
     * announces nothing and one that commits is never silently unannounced.
     */
    private void announcePaid(PaymentOrder order, Invoice invoice) {
        SalesPackage salesPackage = order.getSalesPackage();
        BigDecimal amount = BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2);

        outbox.record(Topics.BILLING, EventTypes.ORDER_PAID, order.getUserId().toString(), order.getVersion(),
                new OrderPaid(order.getId(), order.getUserId(), order.getPropertyId(), salesPackage.getCode(),
                        salesPackage.getName(), amount, order.getCurrency(), order.getPaidAt()));

        Map<String, String> params = new LinkedHashMap<>();
        params.put("orderId", order.getId().toString());
        params.put("invoiceNumber", invoice.getInvoiceNumber());
        params.put("packageCode", salesPackage.getCode());
        params.put("packageName", salesPackage.getName());
        // PM-SELLER-06: amountPaise is what the template formats (₹3,499); amount
        // (rupees, "3499.00") stays for anything that already reads it.
        params.put("amountPaise", Long.toString(order.getAmountPaise()));
        params.put("amount", amount.toPlainString());
        params.put("currency", order.getCurrency());
        params.put("paidAt", order.getPaidAt().toString());
        params.put("url", "/dashboard/orders/" + order.getId());
        params.put("invoicePdfUrl", "/api/v1/orders/" + order.getId() + "/invoice.pdf");
        if (order.getCouponCode() != null) {
            params.put("couponCode", order.getCouponCode());
            params.put("discount", BigDecimal.valueOf(order.getDiscountPaise()).movePointLeft(2).toPlainString());
            params.put("discountPaise", Long.toString(order.getDiscountPaise()));
        }
        // The dedupe key makes a re-sent request a single receipt; the order can
        // only be paid once anyway, but notification-service should not have to
        // know that.
        BuyerNotifications.request(outbox, "order:" + order.getId() + ":receipt", "billing.receipt",
                order.getUserId(), params);
        // GA4 purchase, server side (BE2-26): queued in this same transaction,
        // so only a committed payment is ever reported, and only once.
        measurementProtocol.queuePurchase(order);
    }

    // -- reads ---------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> history(UUID userId, Pageable pageable) {
        return PageResponse.from(
                orderRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable),
                order -> OrderResponse.from(order, orderPlacements.scopeOf(order)));
    }

    @Transactional(readOnly = true)
    public OrderResponse get(UUID orderId, UUID userId, boolean admin) {
        PaymentOrder order = (admin ? orderRepository.findById(orderId)
                : orderRepository.findByIdAndUserId(orderId, userId))
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        return OrderResponse.from(order, orderPlacements.scopeOf(order), orderPlacements.of(order),
                creditNotes.forOrder(order.getId()),
                invoiceRepository.findByOrderId(order.getId()).map(OrderInvoice::from));
    }

    @Transactional(readOnly = true)
    public InvoiceResponse invoice(UUID orderId, UUID userId) {
        PaymentOrder order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        return invoiceRepository.findByOrderId(order.getId())
                .map(InvoiceResponse::from)
                .orElseThrow(() -> new NotFoundException("Order " + orderId + " has no invoice; it is "
                        + order.getStatus() + ", and only a paid order is invoiced"));
    }

    /**
     * The issued invoice of an order, for its PDF: the buyer's or, for an
     * admin, any. 404 for anyone else and for an order not yet invoiced.
     */
    @Transactional(readOnly = true)
    public Invoice issuedInvoice(UUID orderId, UUID userId, boolean admin) {
        PaymentOrder order = (admin ? orderRepository.findById(orderId)
                : orderRepository.findByIdAndUserId(orderId, userId))
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        return invoiceRepository.findByOrderId(order.getId())
                .orElseThrow(() -> new NotFoundException("Order " + orderId + " has no invoice yet"));
    }

    // -- lifecycle (BE2-19) ---------------------------------------------------

    /**
     * Asks the provider whether an unpaid order was paid after all, and acts
     * on a capture exactly as on its webhook. This is how a lost webhook still
     * fulfils (tech-design §A5.3), and what confirm and expiry rely on.
     * Recorded under the event id {@code reconcile:<paymentId>}, so a repeat
     * is a replay.
     *
     * @return the order's status afterwards; unchanged when the provider
     *         could not be reached
     */
    /** How long after an unpaid order closes the provider is still asked about it (B2-W2-2). */
    static final Duration LATE_CAPTURE_WINDOW = Duration.ofHours(24);
    /** How often, within that window, one closed order is asked about. */
    static final Duration LATE_CAPTURE_POLL = Duration.ofHours(1);

    @Transactional
    public OrderStatus reconcile(UUID orderId) {
        PaymentOrder order = orderRepository.findById(orderId)
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        boolean unpaid = order.getStatus() == OrderStatus.PENDING || order.getStatus() == OrderStatus.FAILED;
        if (!unpaid && !recentlyClosedUnpaid(order)) {
            return order.getStatus();
        }
        // An order made with another provider (before a switch) is not this one's to answer for.
        if (!gateway.name().equals(order.getGateway())) {
            return order.getStatus();
        }
        List<PaymentGateway.GatewayPayment> found;
        try {
            found = gateway.fetchOrderPayments(order.getGatewayOrderId());
        } catch (RuntimeException ex) {
            log.warn("Could not reconcile order {} now: {}", order.getId(), ex.getMessage());
            return order.getStatus();
        }
        Optional<PaymentGateway.GatewayPayment> captured = found.stream()
                .filter(PaymentGateway.GatewayPayment::captured)
                .findFirst();
        if (captured.isEmpty()) {
            if (!unpaid) {
                // Asked about a closed order: not again for a while (see dueForLateCaptureCheck).
                jdbc.sql("UPDATE orders SET reconciled_at = :now WHERE id = :id")
                        .param("now", Timestamp.from(clock.instant())).param("id", order.getId())
                        .update();
            }
            return order.getStatus();
        }
        PaymentGateway.GatewayPayment payment = captured.get();
        PaymentGateway.WebhookEvent event = new PaymentGateway.WebhookEvent("reconcile:" + payment.id(),
                "payment.captured", order.getGatewayOrderId(), payment.id(), true, null, payment.amountPaise(),
                payment.currency());
        String payload = "{\"source\":\"reconciliation\",\"orderId\":\"" + order.getId()
                + "\",\"amount\":" + payment.amountPaise() + "}";
        eventRecorder.recordIfNew(gateway.name(), event.eventId(), event.eventType(), payload)
                .ifPresent(record -> {
                    log.info("Order {}: payment {} found by reconciliation", order.getId(), payment.id());
                    apply(record, event);
                });
        return order.getStatus();
    }

    /** PENDING orders old enough to reconcile, oldest first, for the job. */
    @Transactional(readOnly = true)
    public List<UUID> dueForReconciliation(int limit) {
        return orderRepository.findPendingIdsCreatedBefore(clock.instant().minus(payments.reconcileAfter()),
                PageRequest.of(0, limit));
    }

    /**
     * An EXPIRED or CANCELLED order with no payment on it, closed within the
     * last {@link #LATE_CAPTURE_WINDOW}: a capture the provider took for it may
     * have had its webhook lost, and must reach the late-capture refund rather
     * than stay captured with nothing delivered (B2-W2-2).
     */
    private boolean recentlyClosedUnpaid(PaymentOrder order) {
        return (order.getStatus() == OrderStatus.EXPIRED || order.getStatus() == OrderStatus.CANCELLED)
                && order.getGatewayPaymentId() == null
                && order.getUpdatedAt() != null
                && order.getUpdatedAt().isAfter(clock.instant().minus(LATE_CAPTURE_WINDOW));
    }

    /**
     * Closed, unpaid orders to ask the provider about, for the reconciliation
     * job: each at most once per {@link #LATE_CAPTURE_POLL} while it is within
     * {@link #LATE_CAPTURE_WINDOW} of closing.
     */
    @Transactional(readOnly = true)
    public List<UUID> dueForLateCaptureCheck(int limit) {
        Instant now = clock.instant();
        return jdbc.sql("""
                SELECT id FROM orders
                WHERE status IN ('EXPIRED', 'CANCELLED') AND gateway_payment_id IS NULL AND gateway = :gateway
                  AND updated_at > :since AND updated_at < :settled
                  AND (reconciled_at IS NULL OR reconciled_at < :pollBefore)
                ORDER BY updated_at LIMIT :limit
                """)
                .param("gateway", gateway.name())
                .param("since", Timestamp.from(now.minus(LATE_CAPTURE_WINDOW)))
                .param("settled", Timestamp.from(now.minus(payments.reconcileAfter())))
                .param("pollBefore", Timestamp.from(now.minus(LATE_CAPTURE_POLL)))
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    /** PENDING and FAILED orders past their {@code expiresAt}, for the expiry job. */
    @Transactional(readOnly = true)
    public List<UUID> dueForExpiry(int limit) {
        return orderRepository.findExpiredIds(clock.instant(), PageRequest.of(0, limit));
    }

    /**
     * Expires one unpaid order past its time: first asks the provider, so a
     * payment whose webhook is late is fulfilled rather than refunded, then
     * gives back whatever the order held. A capture after this is refunded.
     *
     * @return whether this call expired it
     */
    @Transactional
    public boolean expire(UUID orderId) {
        OrderStatus now = reconcile(orderId);
        if (now != OrderStatus.PENDING && now != OrderStatus.FAILED) {
            return false;
        }
        PaymentOrder order = orderRepository.findById(orderId).orElseThrow();
        if (order.getExpiresAt().isAfter(clock.instant()) || !order.expire()) {
            return false;
        }
        placementService.cancelForOrder(order.getId());
        couponService.release(order.getId());
        orderRepository.save(order);
        log.info("Order {} expired unpaid", order.getId());
        return true;
    }

    /** {@code POST /orders/{id}/cancel}: the buyer gives up on a PENDING order. */
    @Transactional
    public OrderStatusResponse cancel(UUID orderId, UUID userId) {
        PaymentOrder order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        if (!order.cancel()) {
            throw new BillingConflictException(BillingConflictException.ORDER_NOT_PENDING,
                    "Only an order waiting for payment can be cancelled; this one is " + order.getStatus());
        }
        placementService.cancelForOrder(order.getId());
        couponService.release(order.getId());
        orderRepository.save(order);
        return new OrderStatusResponse(order.getStatus());
    }

    /**
     * {@code POST /orders/{id}/retry}: a new order, with a new provider order,
     * for the same package, listing, coupon and buyer state as a FAILED,
     * EXPIRED or CANCELLED one. Every check of a fresh checkout applies again.
     */
    @Transactional
    public CheckoutResponse retry(UUID orderId, UUID userId) {
        // Taken first, so two retries of one order (or a retry and the
        // webhook of a capture on it) are serialised on the row.
        jdbc.sql("SELECT id FROM orders WHERE id = :id AND user_id = :user FOR UPDATE")
                .param("id", orderId).param("user", userId).query(UUID.class).optional();
        PaymentOrder order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        if (!order.getStatus().isRetryable()) {
            throw new BillingConflictException(BillingConflictException.ORDER_NOT_RETRYABLE,
                    "Only a failed, expired or cancelled order can be tried again; this one is "
                            + order.getStatus());
        }
        if (orderRepository.existsByRetryOf(order.getId())) {
            throw new BillingConflictException(BillingConflictException.ORDER_NOT_RETRYABLE,
                    "This order has been tried again already; pay the newer order");
        }
        // The old order is closed in this transaction (B2-W2-1): a FAILED one
        // could still be paid on its provider order, and would then be
        // fulfilled a second time. Closed, a capture on it is refunded. Its
        // coupon use goes back first, so the new order can take it again.
        if (order.supersede()) {
            placementService.cancelForOrder(order.getId());
        }
        couponService.release(order.getId());
        orderRepository.saveAndFlush(order);
        CheckoutRequest again = new CheckoutRequest(order.getSalesPackage().getCode(), order.getPropertyId(),
                null, order.getCouponCode(), order.getBuyerState(),
                new CheckoutAnalytics(order.getGaClientId()));
        return checkout(userId, again, null, order.getId());
    }

    /**
     * {@code POST /orders/{id}/confirm}: the browser is back from the
     * provider's checkout. The signature it brings is checked, and then the
     * provider is asked; what the browser says is never enough to fulfil.
     */
    @Transactional
    public OrderStatusResponse confirm(UUID orderId, UUID userId, ConfirmRequest request) {
        PaymentOrder order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        if (!request.gatewayOrderId().equals(order.getGatewayOrderId())
                || !gateway.verifyCheckoutSignature(request.gatewayOrderId(), request.gatewayPaymentId(),
                        request.signature())) {
            log.warn("Order {}: checkout confirmation with a signature that does not verify", order.getId());
            throw PaymentSignatureException.checkout();
        }
        return new OrderStatusResponse(reconcile(order.getId()));
    }
}
