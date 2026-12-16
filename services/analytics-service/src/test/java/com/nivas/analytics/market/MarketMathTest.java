package com.nivas.analytics.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MarketMathTest {

    private static final double[] ONE_TO_FIVE = { 1, 2, 3, 4, 5 };

    @Test
    @DisplayName("sorted drops nulls and non-finite values and orders the rest")
    void sortedCleansInput() {
        double[] sorted = MarketMath.sorted(Arrays.asList(
                new BigDecimal("30"), null, 10, Double.NaN, 20.5, Double.POSITIVE_INFINITY));
        assertThat(sorted).containsExactly(10, 20.5, 30);
    }

    @Test
    @DisplayName("median of an odd count is the middle value, of an even count the mean of the middle two")
    void median() {
        assertThat(MarketMath.median(ONE_TO_FIVE)).isEqualTo(3);
        assertThat(MarketMath.median(new double[] { 1, 2, 3, 10 })).isEqualTo(2.5);
        assertThat(MarketMath.median(new double[] { 7 })).isEqualTo(7);
        assertThat(MarketMath.median(new double[0])).isNaN();
    }

    @Test
    @DisplayName("percentiles interpolate linearly, as percentile_cont does")
    void percentileInterpolates() {
        assertThat(MarketMath.percentile(ONE_TO_FIVE, 0)).isEqualTo(1);
        assertThat(MarketMath.percentile(ONE_TO_FIVE, 25)).isEqualTo(2);
        assertThat(MarketMath.percentile(ONE_TO_FIVE, 75)).isEqualTo(4);
        assertThat(MarketMath.percentile(ONE_TO_FIVE, 100)).isEqualTo(5);
        // rank = 0.9 * 3 = 2.7 -> 30 + 0.7 * (40 - 30)
        assertThat(MarketMath.percentile(new double[] { 10, 20, 30, 40 }, 90)).isCloseTo(37, within(1e-9));
    }

    @Test
    void percentileRejectsOutOfRange() {
        assertThatThrownBy(() -> MarketMath.percentile(ONE_TO_FIVE, 101))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MarketMath.percentile(ONE_TO_FIVE, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("percentile rank counts values below, and ties as half")
    void percentileRank() {
        assertThat(MarketMath.percentileRank(ONE_TO_FIVE, 0)).isEqualTo(0);
        assertThat(MarketMath.percentileRank(ONE_TO_FIVE, 6)).isEqualTo(100);
        // 2 below, 1 equal -> (2 + 0.5) / 5
        assertThat(MarketMath.percentileRank(ONE_TO_FIVE, 3)).isEqualTo(50);
        assertThat(MarketMath.percentileRank(ONE_TO_FIVE, 3.5)).isEqualTo(60);
        // A uniform market: the listing is exactly typical, not the cheapest.
        assertThat(MarketMath.percentileRank(new double[] { 9, 9, 9, 9 }, 9)).isEqualTo(50);
        assertThat(MarketMath.percentileRank(new double[] { 1, 2, 2, 2, 3 }, 2)).isEqualTo(50);
        assertThat(MarketMath.percentileRank(new double[0], 1)).isNaN();
    }

    @Test
    @DisplayName("band is judged by distance from the median with a 10% tolerance")
    void band() {
        assertThat(MarketMath.band(100, 100)).isEqualTo(PriceBand.AT_MARKET);
        assertThat(MarketMath.band(110, 100)).isEqualTo(PriceBand.AT_MARKET);
        assertThat(MarketMath.band(90, 100)).isEqualTo(PriceBand.AT_MARKET);
        assertThat(MarketMath.band(110.01, 100)).isEqualTo(PriceBand.ABOVE_MARKET);
        assertThat(MarketMath.band(89.99, 100)).isEqualTo(PriceBand.BELOW_MARKET);
        assertThat(MarketMath.band(50, Double.NaN)).isNull();
        assertThat(MarketMath.band(50, 0)).isNull();
    }

    @Test
    @DisplayName("money and one-decimal rounding never leak NaN into JSON")
    void rounding() {
        assertThat(MarketMath.money(1234.567)).isEqualByComparingTo("1234.57");
        assertThat(MarketMath.money(Double.NaN)).isNull();
        assertThat(MarketMath.oneDecimal(33.333)).isEqualTo(33.3);
        assertThat(MarketMath.oneDecimal(Double.NaN)).isNull();
    }

    @Test
    @DisplayName("percentiles of a skewed market ignore the penthouse")
    void skewedMarket() {
        double[] prices = MarketMath.sorted(List.of(10_000, 10_500, 11_000, 11_500, 12_000, 95_000));
        assertThat(MarketMath.median(prices)).isEqualTo(11_250);
        assertThat(MarketMath.percentile(prices, 75)).isEqualTo(11_875);
    }
}
