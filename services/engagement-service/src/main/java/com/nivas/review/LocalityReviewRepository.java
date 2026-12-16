package com.nivas.review;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.nivas.review.domain.LocalityReview;

public interface LocalityReviewRepository extends JpaRepository<LocalityReview, UUID> {

    List<LocalityReview> findByLocalityIdOrderByCreatedAtDesc(UUID localityId, Limit limit);

    Page<LocalityReview> findByLocalityIdOrderByCreatedAtDesc(UUID localityId, Pageable pageable);

    Optional<LocalityReview> findByLocalityIdAndUserId(UUID localityId, UUID userId);

    long countByLocalityId(UUID localityId);

    /**
     * The aggregate, computed in one pass.
     *
     * <p>{@code avg} ignores nulls, which is exactly the wanted behaviour: a
     * resident who left "connectivity" blank should not drag that average down,
     * and counting them as zero would be a lie about what they said.
     */
    @Query("""
            SELECT avg(r.rating), avg(r.safety), avg(r.connectivity), avg(r.amenities),
                   avg(r.greenery), avg(r.valueForMoney), count(r)
            FROM LocalityReview r
            WHERE r.localityId = :localityId
            """)
    Object[] aggregateFor(@Param("localityId") UUID localityId);

    /**
     * The star histogram, for the 5/4/3/2/1 bars.
     *
     * <p>Worth showing next to the mean: 4.0 from a hundred fours and 4.0 from
     * fifty fives and fifty threes describe very different places, and the
     * average alone hides that completely.
     */
    @Query("""
            SELECT r.rating, count(r) FROM LocalityReview r
            WHERE r.localityId = :localityId GROUP BY r.rating ORDER BY r.rating DESC
            """)
    List<Object[]> ratingHistogram(@Param("localityId") UUID localityId);
}
