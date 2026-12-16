package com.nivas.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConversionTest {

    @Test
    void leadsPerHundredViews() {
        assertThat(SellerAnalyticsService.conversion(200, 5)).isEqualTo(2.5);
        assertThat(SellerAnalyticsService.conversion(4, 4)).isEqualTo(100.0);
    }

    @Test
    void noViewsMeansNoRate() {
        assertThat(SellerAnalyticsService.conversion(0, 3)).isNull();
    }

    /** PM-30: enquiries can arrive without a recorded view; "250 per 100 views" is not a rate. */
    @Test
    void moreLeadsThanViewsIsNotARate() {
        assertThat(SellerAnalyticsService.conversion(2, 5)).isNull();
    }
}
