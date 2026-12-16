package com.nivas.analytics.digest;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.NotFoundException;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Runs the weekly digest now, for UAT and local testing (T-27, BE2-28):
 * {@code POST /api/v1/analytics/admin/jobs/weekly-digest/run[?weekStart=YYYY-MM-DD]}.
 * ADMIN only; 404 in production ({@code NIVAS_ENV=production}). Without
 * {@code weekStart}, the last full week. A week already sent is not sent
 * again: the answer's {@code requested} is then 0.
 */
@RestController
@RequestMapping("/api/v1/analytics/admin/jobs")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Analytics jobs (admin, non-production)")
public class WeeklyDigestController {

    private final WeeklyDigestJob digest;
    private final boolean production;

    public WeeklyDigestController(WeeklyDigestJob digest,
            @Value("${nivas.env:${NIVAS_ENV:local}}") String environment) {
        this.digest = digest;
        this.production = "production".equalsIgnoreCase(environment.trim());
    }

    @PostMapping("/weekly-digest/run")
    @Operation(summary = "Request the weekly seller digest now (not in production)")
    public ResponseEntity<Map<String, Object>> run(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekStart) {
        if (production) {
            throw new NotFoundException("No such job");
        }
        LocalDate week = weekStart == null ? digest.lastWeek() : weekStart;
        if (week.getDayOfWeek() != DayOfWeek.MONDAY) {
            throw new BadRequestException("weekStart must be a Monday");
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of("job", "weekly-digest", "weekStart", week.toString(), "requested", digest.run(week)));
    }
}
