package com.nivas.savedsearch;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.exception.NotFoundException;
import com.nivas.savedsearch.domain.AlertFrequency;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * T-15: run an alert pass now, so UAT and the e2e suite need not wait for the
 * digest schedule. ADMIN only (the platform guards {@code /api/v1/admin/**}),
 * and absent in production (404).
 */
@RestController
@RequestMapping("/api/v1/admin/alerts")
@Tag(name = "Admin: alerts", description = "Run saved-search alerts now (not in production)")
public class AlertAdminController {

    private final SavedSearchAlertJob job;
    private final boolean production;

    public AlertAdminController(SavedSearchAlertJob job, @Value("${nivas.env:${NIVAS_ENV:}}") String environment) {
        this.job = job;
        this.production = "production".equalsIgnoreCase(environment == null ? "" : environment.strip());
    }

    @PostMapping("/run")
    @Operation(summary = "Send what one frequency's run would send, now")
    public ResponseEntity<Map<String, Object>> run(@RequestParam AlertFrequency frequency) {
        if (production) {
            throw new NotFoundException("Not found");
        }
        if (!frequency.alerts()) {
            throw new com.nivas.common.exception.BadRequestException("frequency must be INSTANT, DAILY or WEEKLY");
        }
        int sent = job.run(frequency, true);
        return ResponseEntity.accepted().body(Map.of("frequency", frequency.name(), "sent", sent));
    }
}
