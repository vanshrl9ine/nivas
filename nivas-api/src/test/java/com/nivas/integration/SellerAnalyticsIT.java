package com.nivas.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.nivas.analytics.SellerAnalyticsService;
import com.nivas.analytics.ViewCounterService;
import com.nivas.analytics.dto.AnalyticsDtos.DailyPoint;
import com.nivas.analytics.dto.AnalyticsDtos.ListingAnalytics;
import com.nivas.analytics.dto.AnalyticsDtos.ListingPerformance;
import com.nivas.analytics.dto.AnalyticsDtos.PortfolioOverview;
import com.nivas.catalog.dto.PropertyDtos.PropertyDetailResponse;
import com.nivas.common.exception.ForbiddenException;
import com.nivas.security.AppUserPrincipal;
import com.nivas.support.IntegrationTest;
import com.nivas.support.TestListings;
import com.nivas.support.TestPlans;

/**
 * The seller dashboard, end to end: a view is recorded in Redis, flushed into
 * the daily table by the background job, and read back as a chart.
 *
 * <p>The scoping assertions are the point. View and enquiry counts are
 * commercially sensitive — knowing which of a rival's listings is drawing
 * interest is worth money — so a leak here is a real defect, not a cosmetic
 * one, and it is the kind that a single-seller test would never notice.
 */
@IntegrationTest
class SellerAnalyticsIT {

    private static final Duration FLUSH_TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private SellerAnalyticsService analytics;

    @Autowired
    private ViewCounterService viewCounter;

    @Autowired
    private TestListings listings;

    @Autowired
    private TestPlans plans;

    private AppUserPrincipal seller;
    private AppUserPrincipal rival;

    @BeforeEach
    void setUp() {
        seller = listings.newSeller();
        rival = listings.newSeller();
        plans.grantGenerousQuota(seller.getId());
        plans.grantGenerousQuota(rival.getId());
    }

    @Test
    @DisplayName("views reach the dashboard through Redis and the flush job")
    void viewsAreCountedPerListing() {
        PropertyDetailResponse popular = published("The one everybody looks at");
        PropertyDetailResponse quiet = published("The one nobody looks at");

        // Distinct viewer keys: the counter dedupes per viewer so that a refresh
        // loop cannot inflate a listing, and a test using one key would record
        // exactly one view no matter how many times it asked.
        record(popular.id(), 12);
        record(quiet.id(), 3);

        await().atMost(FLUSH_TIMEOUT).untilAsserted(() -> {
            PortfolioOverview overview = analytics.overview(seller.getId(), 30);

            assertThat(overview.viewsInPeriod()).isEqualTo(15);
            assertThat(overview.activeListings()).isEqualTo(2);

            assertThat(overview.topListings())
                    .as("busiest first — that ordering is the whole point of the table")
                    .extracting(ListingPerformance::propertyId)
                    .containsExactly(popular.id(), quiet.id());
        });
    }

    @Test
    @DisplayName("a seller sees only their own numbers")
    void analyticsAreScopedToTheOwner() {
        PropertyDetailResponse mine = published("Mine");
        PropertyDetailResponse theirs = listings.published(rival, "Theirs", new BigDecimal("50000"));

        record(mine.id(), 4);
        record(theirs.id(), 9);

        await().atMost(FLUSH_TIMEOUT).untilAsserted(() ->
                assertThat(analytics.overview(seller.getId(), 30).viewsInPeriod()).isEqualTo(4));

        // Not merely absent from the totals — unreachable by id.
        assertThatThrownBy(() -> analytics.forListing(theirs.id(), seller.getId(), 30))
                .isInstanceOf(ForbiddenException.class);

        assertThat(analytics.overview(rival.getId(), 30).viewsInPeriod()).isEqualTo(9);
    }

    @Test
    @DisplayName("the chart has a point for every day, including the empty ones")
    void seriesGapsAreFilledWithZero() {
        published("Something to chart");

        PortfolioOverview overview = analytics.overview(seller.getId(), 30);

        // Without gap filling a chart draws a straight line between two distant
        // points, which reads as steady traffic on days that had none.
        assertThat(overview.viewSeries()).hasSize(30);
        assertThat(overview.viewSeries()).extracting(DailyPoint::day)
                .endsWith(LocalDate.now())
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("conversion is null rather than zero when nobody has looked yet")
    void conversionIsNullWithoutViews() {
        published("Brand new, nobody has seen it");

        PortfolioOverview overview = analytics.overview(seller.getId(), 30);

        // Zero would read as "nobody enquires", which is a judgement about a
        // listing that has not had its chance yet.
        assertThat(overview.conversionPer100Views()).isNull();
        assertThat(overview.viewsChangePercent())
                .as("no baseline period means no percentage change to report")
                .isNull();
    }

    @Test
    @DisplayName("market comparison says so when there is nothing to compare against")
    void marketComparisonNeedsASample() {
        PropertyDetailResponse listing = published("A listing with an unusual shape");

        ListingAnalytics detail = analytics.forListing(listing.id(), seller.getId(), 30);

        assertThat(detail.propertyId()).isEqualTo(listing.id());
        assertThat(detail.marketComparison()).isNotNull();

        // Percentiles over one or two listings describe the sample, not the
        // market. Saying nothing is better than saying something wrong about a
        // seller's price.
        if (detail.marketComparison().comparableListings() < 3) {
            assertThat(detail.marketComparison().yourPercentile()).isNull();
            assertThat(detail.marketComparison().verdict()).contains("Not enough");
        } else {
            assertThat(detail.marketComparison().yourPercentile()).isBetween(0, 100);
            assertThat(detail.marketComparison().medianPrice()).isNotNull();
        }
    }

    // -- helpers -------------------------------------------------------------

    private PropertyDetailResponse published(String title) {
        return listings.published(seller, title, new BigDecimal("45000"));
    }

    private void record(UUID propertyId, int viewers) {
        for (int i = 0; i < viewers; i++) {
            viewCounter.recordView(propertyId, "viewer-" + UUID.randomUUID());
        }
    }
}
