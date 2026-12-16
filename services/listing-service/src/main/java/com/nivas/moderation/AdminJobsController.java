package com.nivas.moderation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.catalog.lifecycle.ListingExpiryRun;
import com.nivas.common.NivasEnvironment;
import com.nivas.common.exception.NotFoundException;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Runs scheduled listing jobs now, so UAT and fixtures with backdated expiries
 * need not wait for the schedule (T-27). Admins only, and never in production,
 * where the route answers 404 as if it did not exist.
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Listing jobs", description = "Operations jobs (admin)")
public class AdminJobsController {

    private final ListingExpiryRun expiry;
    private final boolean production;

    public AdminJobsController(ListingExpiryRun expiry, @Value("${NIVAS_ENV:}") String nivasEnv) {
        this.expiry = expiry;
        this.production = NivasEnvironment.isProduction(nivasEnv);
    }

    @PostMapping("/api/v1/admin/listings/jobs/expiry/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Run the expiry and expiring-soon job now (not in production)")
    public ListingExpiryRun.Result runExpiry() {
        if (production) {
            throw new NotFoundException("No such job");
        }
        return expiry.run();
    }
}
