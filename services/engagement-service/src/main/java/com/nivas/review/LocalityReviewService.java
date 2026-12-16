package com.nivas.review;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.common.PageResponse;
import com.nivas.listingref.ListingCard;
import com.nivas.listingref.ListingReplica;
import com.nivas.review.domain.LocalityReview;
import com.nivas.review.dto.ReviewDtos.LocalityOverview;
import com.nivas.review.dto.ReviewDtos.RatingSummary;
import com.nivas.review.dto.ReviewDtos.ReviewResponse;
import com.nivas.review.dto.ReviewDtos.UpsertReviewRequest;
import com.nivas.searchclient.SearchClient;

/**
 * Resident reviews of a neighbourhood, and the page they appear on.
 */
@Service
public class LocalityReviewService {

    private static final int REVIEWS_ON_PAGE = 20;
    private static final int LISTINGS_ON_PAGE = 6;

    private static final int MAX_PAGE_SIZE = 50;

    private final LocalityReviewRepository repository;
    private final LocalityClient localities;
    private final ReviewerNameRepository reviewerNames;
    private final SearchClient searchClient;
    private final ListingReplica replica;
    private final TransactionTemplate tx;

    public LocalityReviewService(LocalityReviewRepository repository, LocalityClient localities,
            ReviewerNameRepository reviewerNames, SearchClient searchClient, ListingReplica replica,
            PlatformTransactionManager transactionManager) {
        this.tx = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.localities = localities;
        this.reviewerNames = reviewerNames;
        this.searchClient = searchClient;
        this.replica = replica;
    }

    /**
     * Writes a review, or replaces the author's existing one.
     *
     * <p>Upsert rather than insert. One review per person per locality is
     * enforced by a unique constraint, and the cheapest way to move an average
     * would otherwise be to post the same opinion twenty times. Someone whose
     * view genuinely changed should be able to say so — that is an edit.
     *
     * <p>The locality is resolved (and the slug validated) through listing-service
     * before the transaction opens, so a slow lookup never holds a connection.
     */
    public ReviewResponse upsert(String localitySlug, UUID userId, UpsertReviewRequest request) {
        LocalityRef locality = localities.require(localitySlug);
        LocalityReview saved = tx.execute(status -> save(locality, userId, request));
        return toResponses(List.of(saved)).getFirst();
    }

    private LocalityReview save(LocalityRef locality, UUID userId, UpsertReviewRequest request) {

        LocalityReview review = repository
                .findByLocalityIdAndUserId(locality.id(), userId)
                .orElseGet(() -> new LocalityReview(locality.id(), userId, request.rating()));

        review.update(request.rating(), request.safety(), request.connectivity(),
                request.amenities(), request.greenery(), request.valueForMoney(),
                request.title(), request.body(), request.yearsLived());

        return repository.save(review);
    }

    /**
     * The locality page.
     *
     * <p>Not one transaction: it is three reads, one of them an HTTP call, and
     * none of them needs to be consistent with the others to the millisecond.
     */
    public LocalityOverview overview(String localitySlug) {
        LocalityRef locality = localities.require(localitySlug);

        List<ReviewResponse> reviews = toResponses(repository
                .findByLocalityIdOrderByCreatedAtDesc(locality.id(), Limit.of(REVIEWS_ON_PAGE)));

        // Listings in this locality, from search — the same query the search page
        // would run, so the two can never disagree about what is live. If search
        // is down, the listing replica stands in: possibly a little behind, but a
        // locality page without its listings is worse than one slightly stale.
        Map<String, Object> query = Map.of("localitySlugs", List.of(locality.slug()), "page", 0,
                "size", LISTINGS_ON_PAGE);
        ListingReplica.LocalityListings listings = searchClient.trySearch(query)
                .map(response -> new ListingReplica.LocalityListings(response.results().totalElements(),
                        response.results().content().stream().map(ListingCard::fromSearch).toList()))
                .orElseGet(() -> replica.activeInLocality(locality.id(), LISTINGS_ON_PAGE));

        return new LocalityOverview(locality, summaryFor(locality.id()), reviews, listings.total(),
                listings.listings());
    }

    /** All reviews, newest first. Public: reading reviews is browsing. */
    public PageResponse<ReviewResponse> reviews(String localitySlug, int page, int size) {
        LocalityRef locality = localities.require(localitySlug);
        Page<LocalityReview> found = repository.findByLocalityIdOrderByCreatedAtDesc(locality.id(),
                PageRequest.of(Math.max(0, page), Math.clamp(size, 1, MAX_PAGE_SIZE)));
        return PageResponse.of(toResponses(found.getContent()), found.getNumber(), found.getSize(),
                found.getTotalElements());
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

    /** One query for every author's name, rather than one per review. */
    private List<ReviewResponse> toResponses(List<LocalityReview> reviews) {
        Map<UUID, String> names = new HashMap<>();
        reviewerNames.findByUserIdIn(reviews.stream().map(LocalityReview::getUserId).distinct().toList())
                .forEach(name -> names.put(name.getUserId(), name.getFirstName()));
        return reviews.stream().map(review -> toResponse(review, names.get(review.getUserId()))).toList();
    }

    private ReviewResponse toResponse(LocalityReview review, String firstName) {
        /*
         * First name only. A review is a public statement about a place; the
         * reviewer's full identity is not part of it, and publishing an email or
         * a full name alongside "the water supply here is unreliable" is how a
         * portal gets someone into an argument with their landlord.
         */
        String author = firstName == null || firstName.isBlank() ? "A resident" : firstName;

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
