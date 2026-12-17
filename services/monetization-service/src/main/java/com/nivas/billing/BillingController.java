package com.nivas.billing;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.domain.Subscription;
import com.nivas.billing.dto.BillingDtos.CheckoutRequest;
import com.nivas.billing.dto.BillingDtos.CheckoutResponse;
import com.nivas.billing.dto.BillingDtos.EntitlementsResponse;
import com.nivas.billing.dto.BillingDtos.InvoiceResponse;
import com.nivas.billing.dto.BillingDtos.OrderResponse;
import com.nivas.billing.dto.BillingDtos.PackageResponse;
import com.nivas.billing.invoice.Invoice;
import com.nivas.billing.invoice.InvoicePdf;
import com.nivas.common.PageResponse;
import com.nivas.common.exception.NotFoundException;
import com.nivas.placement.PlacementService;
import com.nivas.billing.dto.BillingDtos.ConfirmRequest;
import com.nivas.billing.dto.BillingDtos.OrderStatusResponse;
import com.nivas.billing.webhook.WebhookIntakeFilter;
import com.nivas.contracts.identity.Role;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Billing", description = "Packages, checkout and entitlements")
public class BillingController {

    private final BillingService billingService;
    private final OrderService orderService;
    private final PlacementService placementService;
    private final SaleGate saleGate;
    private final PackagePreviews packagePreviews;
    private final InvoicePdf invoicePdf;

    private final Clock clock;

    public BillingController(BillingService billingService, OrderService orderService,
            PlacementService placementService, SaleGate saleGate, PackagePreviews packagePreviews,
            InvoicePdf invoicePdf, Clock clock) {
        this.packagePreviews = packagePreviews;
        this.invoicePdf = invoicePdf;
        this.billingService = billingService;
        this.orderService = orderService;
        this.placementService = placementService;
        this.saleGate = saleGate;
        this.clock = clock;
    }

    /**
     * The pricing page.
     *
     * <p>Passing a city turns this into a live inventory view: placement
     * packages report how many slots are actually free, so a sold-out audience
     * maximizer can be shown as sold out rather than discovered at checkout.
     *
     * <p>Only what is on sale is listed: a package whose surface has not been
     * delivered yet is left out (PL-10, {@link SaleGate}).
     */
    @GetMapping("/packages")
    @Operation(summary = "Everything available to buy, with live slot availability")
    public List<PackageResponse> packages(
            /*
             * What the inventory is partitioned by: a city for city surfaces, a
             * locality slug for locality ones. Named `city` until locality
             * inventory existed, and that name is still accepted so existing
             * clients keep working — but it is no longer accurate, and new
             * callers should send `scope`.
             */
            @RequestParam(required = false) String scope,
            @Deprecated @RequestParam(required = false) String city,
            /*
             * One of the caller's listings (BE2-20): each placement package then
             * says whether it can promote it, and previews where it would appear,
             * in the listing's own scope. Needs a signed-in caller.
             */
            @RequestParam(required = false) UUID listingId,
            @CurrentUser AppUserPrincipal principal) {

        String effectiveScope = scope != null && !scope.isBlank() ? scope : city;
        LocalDate from = LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Kolkata"));

        if (listingId != null) {
            if (principal == null) {
                throw new SignInRequiredException("Sign in to see packages for a listing");
            }
            return packagePreviews.forListing(saleGate.onSale(billingService.catalogue()), listingId,
                    principal.getId(), from);
        }
        return saleGate.onSale(billingService.catalogue()).stream()
                .map(salesPackage -> PackageResponse.from(salesPackage,
                        freeSlots(salesPackage, effectiveScope, from)))
                .toList();
    }

    private Map<String, Integer> freeSlots(SalesPackage salesPackage, String scope, LocalDate from) {
        if (salesPackage.getSlotsPerSurface().isEmpty()) {
            return null;
        }
        LocalDate to = from.plusDays(salesPackage.getDurationDays());

        Map<String, Integer> free = new LinkedHashMap<>();
        salesPackage.getSlotsPerSurface().keySet().forEach(surface -> {
            // A scoped surface with no scope given has no meaningful answer.
            if (surface.isScoped() && (scope == null || scope.isBlank())) {
                return;
            }
            free.put(surface.name(), placementService.availability(surface, scope, from, to).freeCount());
        });
        return free;
    }

    @GetMapping("/me/entitlements")
    @Operation(summary = "The caller's plan and how much of its quota is used")
    public EntitlementsResponse entitlements(@CurrentUser AppUserPrincipal principal) {
        Subscription subscription = billingService.currentSubscription(principal.getId());
        BillingService.Quota quota = billingService.listingQuota(principal.getId());
        return EntitlementsResponse.from(subscription, quota.used(), quota.remaining());
    }

    @PostMapping("/checkout")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAnyRole('OWNER', 'AGENT', 'ADMIN')")
    @Operation(summary = "Create an order and get what the payment widget needs")
    public CheckoutResponse checkout(@Valid @RequestBody CheckoutRequest request,
            @CurrentUser AppUserPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return orderService.checkout(principal.getId(), request, idempotencyKey);
    }

    @GetMapping("/orders")
    @Operation(summary = "The caller's order history")
    public PageResponse<OrderResponse> orders(@CurrentUser AppUserPrincipal principal,
            @PageableDefault(size = 20) Pageable pageable) {
        return orderService.history(principal.getId(), pageable);
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "One order with its placements and credit notes; the buyer's or, for an admin, any")
    public OrderResponse order(@PathVariable UUID orderId, @CurrentUser AppUserPrincipal principal) {
        return orderService.get(orderId, principal.getId(), principal.getRole() == Role.ADMIN);
    }

    @GetMapping("/orders/{orderId}/invoice")
    @Operation(summary = "The tax invoice for a paid order, with its GST breakdown")
    public InvoiceResponse invoice(@PathVariable UUID orderId, @CurrentUser AppUserPrincipal principal) {
        return orderService.invoice(orderId, principal.getId());
    }

    /**
     * The invoice as a PDF (BE2-21), for the buyer or an admin; 404 for anyone
     * else and before payment. Printed from what the invoice was issued with.
     */
    @GetMapping(value = "/orders/{orderId}/invoice.pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "The tax invoice as a PDF; the buyer's or, for an admin, any")
    public ResponseEntity<byte[]> invoicePdf(@PathVariable UUID orderId, @CurrentUser AppUserPrincipal principal) {
        Invoice invoice = orderService.issuedInvoice(orderId, principal.getId(), principal.getRole() == Role.ADMIN);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(InvoicePdf.fileName(invoice)).build().toString())
                .body(invoicePdf.render(invoice));
    }

    @PostMapping("/orders/{orderId}/confirm")
    @Operation(summary = "Back from the payment page: verify its signature and check the payment with the provider")
    public OrderStatusResponse confirm(@PathVariable UUID orderId, @Valid @RequestBody ConfirmRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return orderService.confirm(orderId, principal.getId(), request);
    }

    @PostMapping("/orders/{orderId}/cancel")
    @Operation(summary = "Give up on an order waiting for payment")
    public OrderStatusResponse cancel(@PathVariable UUID orderId, @CurrentUser AppUserPrincipal principal) {
        return orderService.cancel(orderId, principal.getId());
    }

    @PostMapping("/orders/{orderId}/retry")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "A new order for the same purchase as a failed, expired or cancelled one")
    public CheckoutResponse retry(@PathVariable UUID orderId, @CurrentUser AppUserPrincipal principal) {
        return orderService.retry(orderId, principal.getId());
    }

    /**
     * The provider's webhook.
     *
     * <p>Unauthenticated by necessity — the gateway has no bearer token — and
     * therefore authenticated by signature instead. The raw body is taken as a
     * String rather than a parsed object because the signature is computed over
     * the exact bytes sent; re-serialising a parsed object would change
     * whitespace and key order and break verification.
     *
     * <p>A delivery whose signature does not verify is 401 {@code
     * invalid_signature}: the provider retries it, which is what recovers
     * deliveries made while a secret was being rotated. Every verified
     * delivery is 200, also one that is a replay or that we deliberately
     * ignore: retrying it forever would help nobody. What happened is recorded
     * in {@code payment_events}.
     */
    @PostMapping(value = "/payments/webhook", consumes = "application/json")
    @Operation(summary = "Payment provider webhook (signature-verified, idempotent)")
    public ResponseEntity<Map<String, Object>> webhook(@RequestHeader HttpHeaders headers,
            HttpServletRequest request) throws java.io.IOException {

        // RC-BE-SECURITY-2: only a request that passed WebhookIntakeFilter (size
        // cap, bad-signature limit) is handled. Any other is 404 not_found, as
        // if the route did not exist, and its body is never read. The body is
        // read here, not bound with @RequestBody, so the check comes first;
        // after the filter it is the capped, already-buffered copy.
        String clientIp = (String) request.getAttribute(WebhookIntakeFilter.CLIENT_IP);
        if (clientIp == null) {
            throw new NotFoundException("No such endpoint");
        }
        String rawBody = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        OrderService.WebhookOutcome outcome = orderService.handleWebhook(rawBody, headers, clientIp);
        if (outcome == OrderService.WebhookOutcome.REJECTED) {
            throw PaymentSignatureException.webhook();
        }
        return ResponseEntity.ok(Map.of("received", true,
                "fulfilled", outcome == OrderService.WebhookOutcome.FULFILLED));
    }
}
