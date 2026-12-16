package com.nivas.billing.lifecycle;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.exception.NotFoundException;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Runs a billing job now, for UAT and local testing (T-27):
 * {@code POST /api/v1/admin/billing/jobs/order-expiry/run}. ADMIN only (the
 * shared chain guards {@code /api/v1/admin/**}); 404 in production
 * ({@code NIVAS_ENV=production}) and for a job that does not exist here.
 * {@code plan-expiry} sends the {@code billing.plan_expiring} notices that are
 * due now (BE2-22); a subscription backdated to end within seven days gets one.
 */
@RestController
@RequestMapping("/api/v1/admin/billing/jobs")
@Tag(name = "Billing jobs (admin, non-production)")
public class AdminBillingJobsController {

    private final OrderExpiryJob orderExpiry;
    private final BillingNoticeJob notices;
    private final boolean production;

    public AdminBillingJobsController(OrderExpiryJob orderExpiry, BillingNoticeJob notices,
            @Value("${nivas.env:${NIVAS_ENV:local}}") String environment) {
        this.orderExpiry = orderExpiry;
        this.notices = notices;
        this.production = "production".equalsIgnoreCase(environment.trim());
    }

    @PostMapping("/{job}/run")
    @Operation(summary = "Run a billing job now (not in production)")
    public ResponseEntity<Map<String, Object>> run(@PathVariable String job) {
        if (production) {
            throw new NotFoundException("No such job");
        }
        return switch (job) {
            case "order-expiry" -> ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(Map.of("job", job, "expired", orderExpiry.run()));
            case "plan-expiry" -> ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(Map.of("job", job, "notified", notices.plansExpiring()));
            default -> throw new NotFoundException("No such job");
        };
    }
}
