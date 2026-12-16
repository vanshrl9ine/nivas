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
 * {@code plan-expiry} arrives with BE2-22.
 */
@RestController
@RequestMapping("/api/v1/admin/billing/jobs")
@Tag(name = "Billing jobs (admin, non-production)")
public class AdminBillingJobsController {

    private final OrderExpiryJob orderExpiry;
    private final boolean production;

    public AdminBillingJobsController(OrderExpiryJob orderExpiry,
            @Value("${nivas.env:${NIVAS_ENV:local}}") String environment) {
        this.orderExpiry = orderExpiry;
        this.production = "production".equalsIgnoreCase(environment.trim());
    }

    @PostMapping("/{job}/run")
    @Operation(summary = "Run a billing job now (not in production)")
    public ResponseEntity<Map<String, Object>> run(@PathVariable String job) {
        if (production || !"order-expiry".equals(job)) {
            throw new NotFoundException("No such job");
        }
        int expired = orderExpiry.run();
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("job", job, "expired", expired));
    }
}
