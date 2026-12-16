package com.nivas.indexing;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Operational endpoints for keeping search honest. Under {@code /api/v1/admin},
 * which the shared security configuration restricts to admins as a whole.
 */
@RestController
@RequestMapping("/api/v1/admin/index")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin", description = "Search index operations")
public class AdminIndexController {

    private final IndexRebuilder rebuilder;

    public AdminIndexController(IndexRebuilder rebuilder) {
        this.rebuilder = rebuilder;
    }

    /**
     * Rebuilds the index from listing-service into a new index, then swaps the
     * alias. Search keeps serving the old index throughout.
     */
    @PostMapping("/rebuild")
    @Operation(summary = "Rebuild the search index from listing-service, then swap it in")
    public IndexRebuilder.Result rebuild() {
        return rebuilder.rebuild();
    }
}
