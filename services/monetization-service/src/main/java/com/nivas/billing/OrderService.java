package com.nivas.billing;

import java.math.BigDecimal;
import java.time.Clock;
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
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.domain.OrderStatus;
import com.nivas.billing.domain.PackageType;
import com.nivas.billing.domain.PaymentEvent;
import com.nivas.billing.domain.PaymentOrder;
import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.dto.BillingDtos.CheckoutRequest;
import com.nivas.billing.dto.BillingDtos.CheckoutResponse;
import com.nivas.billing.dto.BillingDtos.OrderResponse;
import com.nivas.billing.coupon.CouponService;
import com.nivas.billing.dto.BillingDtos.InvoiceResponse;
import com.nivas.billing.gateway.PaymentGateway;
import com.nivas.billing.invoice.Invoice;
import com.nivas.billing.creditnote.CreditNoteService;
import com.nivas.billing.webhook.RejectedWebhookLimiter;
import com.nivas.billing.invoice.InvoiceRepository;
import com.nivas.billing.invoice.InvoiceService;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ForbiddenException;
import com.nivas.common.exception.NotFoundException;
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
            RejectedWebhookLimiter rejectedWebhooks, JdbcClient jdbc) {
        this.jdbc = jdbc;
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
            ListingRef listing = requireOwnedListing(request.propertyId(), userId);
            propertyId = listing.getId();
            scope = requireScopeFor(salesPackage, request.city(), listing);
            assertInventoryAvailable(salesPackage, scope);
        }

        String buyerState = request.buyerState() == null || request.buyerState().isBlank()
                ? null : request.buyerState().trim();

        // Flushed at once: a coupon redemption row references the order by
        // foreign key, and is written with plain SQL that Hibernate's deferred
        // insert would otherwise not have reached yet.
        PaymentOrder newOrder = new PaymentOrder(userId, salesPackage, propertyId, scope, gateway.name(), buyerState);
        newOrder.useIdempotencyKey(key);
        PaymentOrder order = orderRepository.saveAndFlush(newOrder);

        if (request.couponCode() != null && !request.couponCode().isBlank()) {
            var redemption = couponService.redeem(request.couponCode(), userId, salesPackage.getCode(),
                    order.getListPricePaise(), order.getId());
            order.applyDiscount(redemption.couponId(), redemption.code(), redemption.discountPaise());
        }

        // Registered with the provider last, so a sold-out slot or a used-up
        // coupon never leaves an order behind at the gateway.
        PaymentGateway.GatewayOrder gatewayOrder = gateway.createOrder(
                order.getId().toString(),
                order.getAmountPaise(),
                order.getCurrency(),
                salesPackage.getName());

        order.attachGatewayOrder(gatewayOrder.gatewayOrderId());
        orderRepository.save(order);

        log.info("Checkout started: order {} for {} by user {}{}", order.getId(), salesPackage.getCode(), userId,
                order.getCouponCode() == null ? "" : " with coupon " + order.getCouponCode());

        return new CheckoutResponse(
                order.getId(),
                gatewayOrder.gatewayOrderId(),
                gatewayOrder.publicKey(),
                order.getAmountPaise(),
                order.getCurrency(),
                salesPackage.getCode(),
                salesPackage.getName(),
                order.getListPricePaise(),
                order.getDiscountPaise(),
                order.getCouponCode());
    }

    /** The order an earlier checkout with the same key made, answered the same way. */
    private CheckoutResponse replay(PaymentOrder order, CheckoutRequest request) {
        boolean samePackage = order.getSalesPackage().getCode().equals(request.packageCode());
        boolean sameListing = java.util.Objects.equals(order.getPropertyId(), request.propertyId());
        if (!samePackage || !sameListing) {
            throw new BillingConflictException(BillingConflictException.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was already used for a different checkout");
        }
        return new CheckoutResponse(
                order.getId(),
                order.getGatewayOrderId(),
                gateway.publicKey(),
                order.getAmountPaise(),
                order.getCurrency(),
                order.getSalesPackage().getCode(),
                order.getSalesPackage().getName(),
                order.getListPricePaise(),
                order.getDiscountPaise(),
                order.getCouponCode());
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
            throw new BadRequestException("This package promotes a listing, so it needs a propertyId");
        }
        ListingRef listing = listings.find(propertyId)
                .filter(ref -> ref.getOwnerId().equals(userId))
                .orElseThrow(() -> new ForbiddenException("You can only promote your own listings"));
        if (!listing.isActive()) {
            throw new BadRequestException("Only a live listing can be promoted; this one is "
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
     * <p>Whatever scope a client sends is ignored, not trusted and not checked:
     * taken unchecked, a seller could promote a listing on another city's home
     * page, or pay for inventory in a city that does not exist (API-8), and the
     * contract (§3.14) has no scope field at all.
     */
    private String requireScopeFor(SalesPackage salesPackage, String requested, ListingRef listing) {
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
        onClientScope(requested, own, locality);
        return own;
    }

    /**
     * What a scope sent by the client does: nothing. It is ignored and the
     * listing's own scope is booked (DEC-42).
     *
     * <p>DEC-42 is a contract deviation awaiting the tech director's ruling
     * (round 1 refused a different scope with 400). This method is the only
     * place that decides it: to refuse again, throw here when {@code requested}
     * is not blank and differs from {@code own} (ignoring case), e.g.
     * {@code BadRequestException("This package promotes a listing in its own city (" + own + "), not " + requested)};
     * the only test to change is {@code BillingFlowIT.aCityPlacementMustBeForTheListingsOwnCity}.
     */
    private static void onClientScope(String requested, String own, boolean locality) {
        if (requested != null && !requested.isBlank() && !requested.trim().equalsIgnoreCase(own)) {
            log.debug("Checkout {} scope sent by the client ignored; the listing's own scope is used",
                    locality ? "locality" : "city");
        }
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

    /**
     * Handles a provider webhook.
     *
     * <p>Order of operations is deliberate: verify, record, then act. The event
     * is written down even when its signature fails, because a forged or
     * misconfigured webhook is exactly the thing worth being able to inspect
     * afterwards; but only a verified delivery claims the event id.
     *
     * @return true when this call fulfilled something; false for a replay,
     *         an unrecognised event, or a rejected signature
     */
    @Transactional
    public boolean handleWebhook(String rawBody, String signatureHeader) {
        return handleWebhook(rawBody, signatureHeader, null);
    }

    /**
     * @param clientIp the sending address, to count a bad signature against
     *                 (BE2-08); null when not known
     */
    @Transactional
    public boolean handleWebhook(String rawBody, String signatureHeader, String clientIp) {
        // Rejected first, before anything in the body is believed, and without
        // reserving an event id: an unverified delivery must not make the
        // genuine one look like a replay. Only hashes of it are kept (BE2-08).
        if (!gateway.verifyWebhookSignature(rawBody, signatureHeader)) {
            rejectedCounter.increment();
            rejectedWebhooks.rejected(clientIp);
            eventRecorder.recordRejected(gateway.name(), rawBody, signatureHeader);
            log.warn("Rejected a webhook with an invalid signature");
            return false;
        }

        Optional<PaymentGateway.WebhookEvent> parsed = gateway.parseWebhook(rawBody);
        if (parsed.isEmpty()) {
            // Providers send far more event types than any application acts on.
            log.debug("Ignoring a webhook we do not act on");
            return false;
        }
        PaymentGateway.WebhookEvent event = parsed.get();

        // Recorded in its own transaction — see PaymentEventRecorder for why the
        // duplicate cannot be caught inline.
        Optional<PaymentEvent> recorded = eventRecorder.recordIfNew(
                gateway.name(), event.eventId(), event.eventType(), rawBody);

        if (recorded.isEmpty()) {
            replayedCounter.increment();
            log.info("Webhook {} already processed; ignoring the replay", event.eventId());
            return false;
        }
        PaymentEvent record = recorded.get();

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
                // Whatever it was holding goes back: slots on sale, the coupon
                // use to the coupon.
                placementService.cancelForOrder(order.getId());
                couponService.release(order.getId());
            }
            orderRepository.save(order);
            record.markProcessed(order.getId());
            eventRecorder.save(record);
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

        // What was captured must be what the order costs, in its currency
        // (BE2-08). A mismatch is not fulfilled; it needs a person.
        if (!capturedAsOrdered(event, order)) {
            if (order.getStatus() != OrderStatus.PAID && order.markFailed("amount_mismatch")) {
                placementService.cancelForOrder(order.getId());
                couponService.release(order.getId());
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

        // markPaid returns false when the order was already paid — a different
        // event id for the same payment, which the event-level check cannot see.
        // A FAILED order (a declined attempt, then a successful retry) is paid
        // and fulfilled like any other.
        if (!order.markPaid(event.gatewayPaymentId(), clock.instant())) {
            replayedCounter.increment();
            record.markProcessed(order.getId());
            eventRecorder.save(record);
            log.info("Order {} was already paid; not fulfilling twice", order.getId());
            return false;
        }

        if (!billingService.fulfil(order)) {
            owesRefund(order, "The promotion slot was sold while you were paying");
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
        order.markRefundDue(reason);
        couponService.release(order.getId());
        refundedCounter.increment();
        log.warn("Order {} was paid but cannot be fulfilled ({}); refunding {} paise",
                order.getId(), reason, order.getAmountPaise());
        tryRefund(order);

        Map<String, String> params = new LinkedHashMap<>();
        params.put("orderId", order.getId().toString());
        params.put("packageName", order.getSalesPackage().getName());
        params.put("amount", BigDecimal.valueOf(order.getAmountPaise()).movePointLeft(2).toPlainString());
        params.put("currency", order.getCurrency());
        params.put("reason", reason);
        params.put("url", "/dashboard/orders/" + order.getId());
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, order.getUserId().toString(), 0,
                new NotificationRequested("order:" + order.getId() + ":refund", "billing.refund",
                        order.getUserId(), null, null, params));
    }

    /** @return whether the provider confirmed the refund */
    private boolean tryRefund(PaymentOrder order) {
        try {
            String refundId = gateway.refund(order.getGatewayPaymentId(), order.getAmountPaise(),
                    order.getId().toString());
            order.markRefunded(refundId, clock.instant());
            log.info("Refunded order {} ({})", order.getId(), refundId);
            return true;
        } catch (RuntimeException e) {
            log.warn("Refund for order {} not confirmed yet; will retry: {}", order.getId(), e.toString());
            return false;
        }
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
        params.put("amount", amount.toPlainString());
        params.put("currency", order.getCurrency());
        params.put("paidAt", order.getPaidAt().toString());
        params.put("url", "/dashboard/orders/" + order.getId());
        if (order.getCouponCode() != null) {
            params.put("couponCode", order.getCouponCode());
            params.put("discount", BigDecimal.valueOf(order.getDiscountPaise()).movePointLeft(2).toPlainString());
        }
        // The dedupe key makes a re-sent request a single receipt; the order can
        // only be paid once anyway, but notification-service should not have to
        // know that.
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, order.getUserId().toString(), 0,
                new NotificationRequested("order:" + order.getId() + ":receipt", "billing.receipt",
                        order.getUserId(), null, null, params));
    }

    // -- reads ---------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> history(UUID userId, Pageable pageable) {
        return PageResponse.from(
                orderRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable),
                OrderResponse::from);
    }

    @Transactional(readOnly = true)
    public OrderResponse get(UUID orderId, UUID userId, boolean admin) {
        PaymentOrder order = (admin ? orderRepository.findById(orderId)
                : orderRepository.findByIdAndUserId(orderId, userId))
                .orElseThrow(() -> NotFoundException.of("Order", orderId));
        return OrderResponse.from(order, orderPlacements.of(order), creditNotes.forOrder(order.getId()));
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
     * Releases slots held by orders that were never paid.
     *
     * <p>Without this an abandoned checkout keeps inventory off the market
     * indefinitely, which costs real revenue on a scarce surface — and, since
     * coupons, keeps a use of a limited coupon from anyone else.
     */
    @Transactional
    public int sweepAbandoned(java.time.Duration ttl) {
        var stale = orderRepository.findStale(clock.instant().minus(ttl));
        stale.forEach(order -> {
            order.markFailed("Abandoned at checkout");
            placementService.cancelForOrder(order.getId());
            // An abandoned checkout must not burn a limited coupon.
            couponService.release(order.getId());
        });
        orderRepository.saveAll(stale);
        if (!stale.isEmpty()) {
            log.info("Swept {} abandoned order(s)", stale.size());
        }
        return stale.size();
    }
}
