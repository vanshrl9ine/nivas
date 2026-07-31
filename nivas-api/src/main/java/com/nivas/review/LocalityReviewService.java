package com.nivas.review;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.auth.UserRepository;
import com.nivas.catalog.LocalityRepository;
import com.nivas.catalog.domain.Locality;
import com.nivas.catalog.dto.PropertyDtos.LocalityResponse;
import com.nivas.common.exception.NotFoundException;
import com.nivas.review.domain.LocalityReview;
import com.nivas.review.dto.ReviewDtos.LocalityOverview;
import com.nivas.review.dto.ReviewDtos.RatingSummary;
import com.nivas.review.dto.ReviewDtos.ReviewResponse;
import com.nivas.review.dto.ReviewDtos.UpsertReviewRequest;
import com.nivas.search.PropertySearchService;
import com.nivas.search.SearchRequestBuilder;
import com.nivas.search.dto.SearchDtos.SearchResponse;

/**
 * Resident reviews of a neighbourhood, and the page they appear on.
 */
@Service
public class LocalityReviewService {

    private static final int REVIEWS_ON_PAGE = 20;
    private static final int LISTINGS_ON_PAGE = 6;

    private final LocalityReviewRepository repository;
    private final LocalityRepository localityRepository;
    private final UserRepository userRepository;
    private final PropertySearchService searchService;

    public LocalityReviewService(LocalityReviewRepository repository,
            LocalityRepository localityRepository, UserRepository userRepository,
            PropertySearchService searchService) {
        this.repository = repository;
        this.localityRepository = localityRepository;
        this.userRepository = userRepository;
        this.searchService = searchService;
    }

    /**
     * Writes a review, or replaces the author's existing one.
     *
     * <p>Upsert rather than insert. One review per person per locality is
     * enforced by a unique constraint, and the cheapest way to move an average
     * would otherwise be to post the same opinion twenty times. Someone whose
     * view genuinely changed should be able to say so — that is an edit.
     */
    @Transactional
    public ReviewResponse upsert(String localitySlug, UUID userId, UpsertReviewRequest request) {
        Locality locality = requireLocality(localitySlug);

        LocalityReview review = repository
                .findByLocalityIdAndUserId(locality.getId(), userId)
                .orElseGet(() -> new LocalityReview(locality.getId(), userId, request.rating()));

        review.update(request.rating(), request.safety(), request.connectivity(),
                request.amenities(), request.greenery(), request.valueForMoney(),
                request.title(), request.body(), request.yearsLived());

        return toResponse(repository.save(review));
    }

    @Transactional(readOnly = true)
    public LocalityOverview overview(String localitySlug) {
        Locality locality = requireLocality(localitySlug);

        List<ReviewResponse> reviews = repository
                .findByLocalityIdOrderByCreatedAtDesc(locality.getId(), Limit.of(REVIEWS_ON_PAGE))
                .stream()
                .map(this::toResponse)
                .toList();

        // Listings in this locality, from the index — the same query the search
        // page would run, so the two can never disagree about what is live.
        SearchResponse listings = searchService.search(SearchRequestBuilder.request()
                .localitySlugs(List.of(locality.getSlug()))
                .paging(0, LISTINGS_ON_PAGE)
                .build());

        return new LocalityOverview(
                LocalityResponse.from(locality),
                summaryFor(locality.getId()),
                reviews,
                listings.results().totalElements(),
                listings.results().content());
    }

    @Transactional(readOnly = true)
    public RatingSummary summaryFor(UUID localityId) {
        Object[] row = repository.aggregateFor(localityId);

        /*
         * A JPQL aggregate over zero rows still returns a row — of nulls, with a
         * count of zero. Reading it without checking would report "0.0 stars",
         * which renders as "terrible" rather than "nobody has said yet".
         */
        Object[] values = row != null && row.length == 1 && row[0] instanceof Object[] nested
                ? nested
                : row;

        long count = values == null || values[6] == null ? 0 : ((Number) values[6]).longValue();
        if (count == 0) {
            return new RatingSummary(null, null, null, null, null, null, 0, Map.of());
        }

        Map<Short, Long> histogram = new LinkedHashMap<>();
        repository.ratingHistogram(localityId)
                .forEach(bucket -> histogram.put(
                        ((Number) bucket[0]).shortValue(), ((Number) bucket[1]).longValue()));

        return new RatingSummary(
                rounded(values[0]), rounded(values[1]), rounded(values[2]),
                rounded(values[3]), rounded(values[4]), rounded(values[5]),
                count, histogram);
    }

    private Locality requireLocality(String slug) {
        return localityRepository.findBySlug(slug)
                .orElseThrow(() -> NotFoundException.of("Locality", slug));
    }

    private ReviewResponse toResponse(LocalityReview review) {
        /*
         * First name only. A review is a public statement about a place; the
         * reviewer's full identity is not part of it, and publishing an email or
         * a full name alongside "the water supply here is unreliable" is how a
         * portal gets someone into an argument with their landlord.
         */
        String author = userRepository.findById(review.getUserId())
                .map(user -> {
                    String name = user.getFullName();
                    if (name == null || name.isBlank()) {
                        return "A resident";
                    }
                    return name.trim().split("\\s+")[0];
                })
                .orElse("A resident");

        return new ReviewResponse(
                review.getId(), review.getRating(), review.getSafety(), review.getConnectivity(),
                review.getAmenities(), review.getGreenery(), review.getValueForMoney(),
                review.getTitle(), review.getBody(), review.getYearsLived(),
                author, review.getCreatedAt());
    }

    /** One decimal. "4.2" is a rating; "4.19999" is a floating-point artefact. */
    private static Double rounded(Object value) {
        if (value == null) {
            return null;
        }
        return Math.round(((Number) value).doubleValue() * 10) / 10.0;
    }
}
