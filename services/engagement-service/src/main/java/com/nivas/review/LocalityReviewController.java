package com.nivas.review;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.PageResponse;
import com.nivas.review.dto.ReviewDtos.LocalityOverview;
import com.nivas.review.dto.ReviewDtos.ReviewResponse;
import com.nivas.review.dto.ReviewDtos.UpsertReviewRequest;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * The dedicated locality page, and the reviews on it.
 */
@RestController
@RequestMapping("/api/v1/localities/{slug}")
@Tag(name = "Locality reviews", description = "What it is like to live somewhere")
public class LocalityReviewController {

    private final LocalityReviewService reviews;

    public LocalityReviewController(LocalityReviewService reviews) {
        this.reviews = reviews;
    }

    /** Everything the page renders, in one request rather than four. */
    @GetMapping("/overview")
    @Operation(summary = "Ratings, reviews and live listings for a locality")
    public LocalityOverview overview(@PathVariable String slug) {
        return reviews.overview(slug);
    }

    /** Every review, newest first. Public: reading reviews is browsing. */
    @GetMapping("/reviews")
    @Operation(summary = "Reviews of this locality, newest first")
    public PageResponse<ReviewResponse> reviews(@PathVariable String slug,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return reviews.reviews(slug, page, size);
    }

    /**
     * PUT because it is an upsert: one review per person per locality, and
     * someone whose view has changed is editing rather than adding.
     */
    @PutMapping("/reviews")
    @Operation(summary = "Write or replace your review of this locality")
    public ReviewResponse upsert(@PathVariable String slug,
            @Valid @RequestBody UpsertReviewRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return reviews.upsert(slug, principal.getId(), request);
    }
}
