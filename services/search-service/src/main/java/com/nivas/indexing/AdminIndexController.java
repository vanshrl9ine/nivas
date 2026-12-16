package com.nivas.indexing;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.search.document.PropertyDocument;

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
    private final SearchIndexInitializer initializer;

    public AdminIndexController(IndexRebuilder rebuilder, SearchIndexInitializer initializer) {
        this.rebuilder = rebuilder;
        this.initializer = initializer;
    }

    /**
     * Whether the live index was built with the mapping this code uses. After a
     * release that adds fields, {@code rebuildRecommended} stays true until a
     * rebuild, because documents written earlier lack the new fields.
     */
    @GetMapping
    @Operation(summary = "Mapping version of the live index against the code's")
    public IndexStatus status() {
        int live = initializer.liveMappingVersion();
        return new IndexStatus(live, PropertyDocument.MAPPING_VERSION, live < PropertyDocument.MAPPING_VERSION);
    }

    public record IndexStatus(int liveMappingVersion, int codeMappingVersion, boolean rebuildRecommended) {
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
