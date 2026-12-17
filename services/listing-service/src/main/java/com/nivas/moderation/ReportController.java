package com.nivas.moderation;

import java.time.Duration;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.PageResponse;
import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.place.PlaceProblems.InvalidParameter;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Report a listing (§3.13, BE1-11), and the admins' list of reports. */
@RestController
@Validated
@Tag(name = "Reports", description = "Visitor reports about listings")
public class ReportController {

    static final int REPORTS_PER_HOUR_PER_IP = 5;
    static final int REPORTS_PER_DAY_PER_USER = 20;

    /**
     * @param reporterId a random id the browser keeps, so a signed-out visitor
     *                   cannot report the same listing twice in a week (T-19)
     */
    public record ReportRequest(@NotNull ReportReason reason, @Size(max = 500) String details, UUID reporterId) {
    }

    private final ReportService reports;
    private final ReporterVerification verification;
    private final RateLimiter rateLimiter;

    public ReportController(ReportService reports, ReporterVerification verification, RateLimiter rateLimiter) {
        this.reports = reports;
        this.verification = verification;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/api/v1/properties/{propertyId}/reports")
    @Operation(summary = "Report a live listing; signed in or not")
    public ResponseEntity<Void> report(@PathVariable UUID propertyId, @Valid @RequestBody ReportRequest body,
            @CurrentUser AppUserPrincipal principal, HttpServletRequest request) {
        limit("listing-reports-ip", "ip:" + RateLimitSubject.clientIp(request), REPORTS_PER_HOUR_PER_IP,
                Duration.ofHours(1));
        if (principal != null) {
            limit("listing-reports-user", "u:" + principal.getId(), REPORTS_PER_DAY_PER_USER, Duration.ofDays(1));
        }
        UUID userId = principal == null ? null : principal.getId();
        // Outside the report's transaction: this may ask identity (W3-QA1-BE1-1).
        boolean phoneVerified = verification.phoneVerified(userId);
        reports.report(propertyId, body.reason(), body.details(), body.reporterId(), userId, phoneVerified);
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/api/v1/admin/listing-reports")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reports, oldest first (admin)")
    public PageResponse<ListingReport> list(@RequestParam(required = false) ReportStatus status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new InvalidParameter("page must be 0 or more and size between 1 and 100");
        }
        return reports.page(status, page, size);
    }

    private void limit(String bucket, String subject, int permits, Duration window) {
        RateLimiter.Decision decision = rateLimiter.tryConsume(bucket, subject, permits, window);
        if (!decision.allowed()) {
            throw new RateLimitExceededException("Too many reports", decision.retryAfter());
        }
    }
}
