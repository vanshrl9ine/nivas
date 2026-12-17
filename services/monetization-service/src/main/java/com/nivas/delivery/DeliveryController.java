package com.nivas.delivery;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.delivery.DeliveryDtos.DayDelivery;
import com.nivas.delivery.DeliveryDtos.DeliveryReport;
import com.nivas.delivery.DeliveryDtos.PlacementDelivery;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** The delivery report of a promotion (§3.14, F-08). Signed-in; buyer or ADMIN, else 404. */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Delivery report")
public class DeliveryController {

    static final String CSV_HEADER = "date,surface,scope,impressions,clicks,leads";
    static final MediaType TEXT_CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final DeliveryService delivery;

    public DeliveryController(DeliveryService delivery) {
        this.delivery = delivery;
    }

    @GetMapping("/orders/{orderId}/delivery")
    @Operation(summary = "What an order's placements delivered, per day")
    public ResponseEntity<DeliveryReport> report(@PathVariable UUID orderId,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(delivery.forOrder(orderId, principal));
    }

    /**
     * The same figures as CSV, one row per placement and day. Without figures
     * there is nothing to download, so analytics being down is 503.
     */
    @GetMapping(value = "/orders/{orderId}/delivery.csv")
    @Operation(summary = "An order's delivery figures as CSV")
    public ResponseEntity<String> csv(@PathVariable UUID orderId, @CurrentUser AppUserPrincipal principal) {
        DeliveryReport report = delivery.forOrder(orderId, principal);
        if (!report.figuresAvailable()) {
            throw new ServiceUnavailableException("Delivery figures are temporarily unavailable. Try again shortly.");
        }
        StringBuilder csv = new StringBuilder(CSV_HEADER).append('\n');
        for (PlacementDelivery placement : report.placements()) {
            for (DayDelivery day : placement.days()) {
                csv.append(day.day()).append(',')
                        .append(cell(placement.surface())).append(',')
                        .append(cell(placement.scopeKey())).append(',')
                        .append(day.impressions()).append(',')
                        .append(day.clicks()).append(',')
                        .append(day.leads()).append('\n');
            }
        }
        return ResponseEntity.ok()
                .contentType(TEXT_CSV)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("delivery-" + orderId + ".csv").build().toString())
                .body(csv.toString());
    }

    @GetMapping("/placements/mine")
    @Operation(summary = "The caller's placements with what each delivered")
    public ResponseEntity<List<PlacementDelivery>> mine(@RequestParam(required = false) UUID listingId,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(delivery.mine(principal.getId(), listingId));
    }

    /** RFC 4180 quoting, and no cell a spreadsheet would run as a formula. */
    static String cell(String value) {
        if (value == null) {
            return "";
        }
        String safe = !value.isEmpty() && "=+-@".indexOf(value.charAt(0)) >= 0 ? "'" + value : value;
        return safe.contains(",") || safe.contains("\"") || safe.contains("\n")
                ? "\"" + safe.replace("\"", "\"\"") + "\"" : safe;
    }
}
