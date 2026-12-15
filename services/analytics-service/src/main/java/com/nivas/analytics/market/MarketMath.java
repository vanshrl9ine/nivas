package com.nivas.analytics.market;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Collection;

/**
 * The statistics behind every market panel, kept free of I/O so they can be
 * tested exhaustively.
 *
 * <p>Percentiles rather than means throughout. Property prices are heavily
 * right-skewed — a couple of penthouses drag an average far above what a
 * typical buyer sees — so the median and quartiles describe the market a
 * listing actually competes in, and the mean does not.
 */
public final class MarketMath {

    /**
     * How far from the median still counts as "at market". Ten percent is
     * roughly the room a buyer expects to negotiate away; a listing inside it is
     * priced like its neighbours in any practical sense.
     */
    public static final double AT_MARKET_TOLERANCE = 0.10;

    private MarketMath() {
    }

    /** Sorted copy of the non-null values. */
    public static double[] sorted(Collection<? extends Number> values) {
        return values.stream()
                .filter(v -> v != null)
                .mapToDouble(Number::doubleValue)
                .filter(v -> !Double.isNaN(v) && !Double.isInfinite(v))
                .sorted()
                .toArray();
    }

    /**
     * The value at percentile {@code p} (0-100), interpolating linearly between
     * the two closest ranks — the same definition as Postgres'
     * {@code percentile_cont} and Excel's {@code PERCENTILE.INC}, so a number on
     * the dashboard can be checked by hand.
     *
     * @param sorted ascending values, as from {@link #sorted}
     * @return NaN for an empty input
     */
    public static double percentile(double[] sorted, double p) {
        if (p < 0 || p > 100) {
            throw new IllegalArgumentException("Percentile must be within 0-100: " + p);
        }
        if (sorted.length == 0) {
            return Double.NaN;
        }
        if (sorted.length == 1) {
            return sorted[0];
        }
        double rank = p / 100.0 * (sorted.length - 1);
        int lower = (int) Math.floor(rank);
        int upper = (int) Math.ceil(rank);
        double fraction = rank - lower;
        return sorted[lower] + (sorted[upper] - sorted[lower]) * fraction;
    }

    public static double median(double[] sorted) {
        return percentile(sorted, 50);
    }

    /**
     * Where {@code value} ranks within {@code sorted}, 0-100: the share of values
     * below it, counting ties as half. Counting ties as half is what makes a
     * listing priced exactly at a uniform market land at 50 rather than at 0 or
     * 100.
     *
     * @return NaN for an empty input
     */
    public static double percentileRank(double[] sorted, double value) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        int below = lowerBound(sorted, value);
        int notAbove = upperBound(sorted, value);
        int equal = notAbove - below;
        return (below + 0.5 * equal) * 100.0 / sorted.length;
    }

    /**
     * Below, at or above the market, judged against the median with
     * {@link #AT_MARKET_TOLERANCE} either side.
     *
     * <p>Judged by distance from the median rather than by percentile rank on
     * purpose. In a tight market where every comparable is within a few rupees
     * per square foot, a percentile would call a listing 2% dearer than the rest
     * "above market"; a buyer would not.
     *
     * @return null when there is no median to compare against
     */
    public static PriceBand band(double value, double median) {
        if (Double.isNaN(median) || median <= 0 || Double.isNaN(value)) {
            return null;
        }
        if (value < median * (1 - AT_MARKET_TOLERANCE)) {
            return PriceBand.BELOW_MARKET;
        }
        if (value > median * (1 + AT_MARKET_TOLERANCE)) {
            return PriceBand.ABOVE_MARKET;
        }
        return PriceBand.AT_MARKET;
    }

    /** Two decimal places, or null for NaN/infinite — no "NaN" in a JSON payload. */
    public static BigDecimal money(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP);
    }

    /** One decimal place, or null for NaN. */
    public static Double oneDecimal(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    /** Index of the first element not less than {@code value}. */
    private static int lowerBound(double[] sorted, double value) {
        int index = Arrays.binarySearch(sorted, value);
        if (index < 0) {
            return -index - 1;
        }
        while (index > 0 && sorted[index - 1] == value) {
            index--;
        }
        return index;
    }

    /** Index of the first element greater than {@code value}. */
    private static int upperBound(double[] sorted, double value) {
        int index = Arrays.binarySearch(sorted, value);
        if (index < 0) {
            return -index - 1;
        }
        while (index < sorted.length && sorted[index] == value) {
            index++;
        }
        return index;
    }
}
