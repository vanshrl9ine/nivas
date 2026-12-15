package com.nivas.internal;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.search.PropertySearchService;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.search.dto.SearchDtos.SearchResponse;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;

/**
 * Search for other services (saved-search alerts, for one).
 *
 * <p>Same query engine as the public endpoint, minus the per-caller rate limit:
 * that limit exists to stop scraping, and applied here it would throttle a
 * nightly alert run to sixty saved searches a minute. Requires an internal
 * service token, and takes the criteria as JSON because a stored saved search
 * is already JSON.
 */
@Hidden
@RestController
@RequestMapping("/internal/search")
public class InternalSearchController {

    private final PropertySearchService searchService;

    public InternalSearchController(PropertySearchService searchService) {
        this.searchService = searchService;
    }

    @PostMapping
    public SearchResponse search(@Valid @RequestBody SearchRequest request) {
        return searchService.search(request);
    }
}
