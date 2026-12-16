package com.nivas.catalog.snapshot;

import java.util.Map;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** One-off operations jobs on listing snapshots (admin only). */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Listing jobs", description = "Operations jobs (admin)")
public class SnapshotJobsController {

    private final SnapshotRepublisher republisher;

    public SnapshotJobsController(SnapshotRepublisher republisher) {
        this.republisher = republisher;
    }

    @PostMapping("/api/v1/admin/listings/snapshots/republish")
    @Operation(summary = "Re-emit every listing's current snapshot so all replicas catch up (launch backfill)")
    public Map<String, Long> republish() {
        return Map.of("republished", republisher.republishAll());
    }
}
