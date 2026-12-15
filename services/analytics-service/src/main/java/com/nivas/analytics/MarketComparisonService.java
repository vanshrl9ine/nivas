package com.nivas.analytics;

import java.util.UUID;

import org.springframework.stereotype.Service;

import com.nivas.analytics.dto.AnalyticsDtos.MarketComparison;
import com.nivas.analytics.dto.AnalyticsDtos.PriceEstimate;
import com.nivas.analytics.dto.AnalyticsDtos.PricePosition;
import com.nivas.analytics.market.ComparableListings;
import com.nivas.analytics.market.ComparableListings.Criteria;
import com.nivas.analytics.market.ComparableScope;
import com.nivas.analytics.market.MarketMath;
import com.nivas.analytics.market.PriceBand;

/**
 * Where a listing's price sits among comparable ones.
 *
 * <p>The most useful thing a portal can tell a seller with a listing nobody is
 * enquiring about, and it needs no data the platform does not already have.
 *
 * <p>The monolith asked Elasticsearch for approximate (t-digest) quartiles and
 * then interpolated a rough position between them, because pulling every
 * comparable price out of the index was too expensive. The comparables now sit
 * in this service's own {@code listing_facts} table, so the figures are exact:
 * real quartiles, and a real percentile rank.
 */
@Service
public class MarketComparisonService {

    /** Below this, percentiles describe the sample rather than the market. */
    static final int MINIMUM_SAMPLE = 3;

    /**
     * A locality needs at least this many comparables before its own figures
     * are used; below it the whole city is the better estimate. Five because a
     * quartile of four listings is one listing.
     */
    static final int MINIMUM_LOCALITY_SAMPLE = 5;

    private final ComparableListings comparables;

    public MarketComparisonService(ComparableListings comparables) {
        this.comparables = comparables;
    }

    /**
     * The total asking price against comparable live listings.
     *
     * <p>Comparable means same city, same listing type, same bedroom count — the
     * axes a buyer actually filters on. Comparing a 1 BHK rental against villas
     * for sale would produce a number that is technically accurate and
     * completely useless.
     */
    public MarketComparison compare(ListingFact listing) {
        if (listing.price() == null) {
            return null;
        }
        double[] prices = MarketMath.sorted(comparables.pricesInCity(
                listing.city(), listing.listingType(), listing.bedrooms(), listing.id()));

        long count = prices.length;
        if (count < MINIMUM_SAMPLE) {
            return new MarketComparison(count, listing.price(), null, null, null, null,
                    "Not enough comparable listings nearby to say yet.");
        }

        Integer position = (int) Math.round(MarketMath.percentileRank(prices, listing.price().doubleValue()));
        return new MarketComparison(count, listing.price(),
                MarketMath.money(MarketMath.median(prices)),
                MarketMath.money(MarketMath.percentile(prices, 25)),
                MarketMath.money(MarketMath.percentile(prices, 75)),
                position, verdict(position, count));
    }

    /**
     * Price per square foot against the median of comparable live listings:
     * same locality, property type, listing type and bedrooms, widening to the
     * city when the locality is too thin to say anything.
     *
     * <p>Per square foot rather than total price, because "dearer than the
     * neighbours" is only advice once a bigger flat is allowed to cost more.
     */
    public PricePosition pricePosition(ListingFact listing) {
        Criteria criteria = new Criteria(listing.city(), listing.localityId(), listing.listingType(),
                listing.propertyType(), listing.bedrooms(), false, listing.id());

        if (listing.pricePerSqft() == null || listing.pricePerSqft().signum() <= 0
                || listing.listingType() == null || listing.propertyType() == null) {
            return new PricePosition(listing.id(), listing.pricePerSqft(), ComparableScope.INSUFFICIENT, 0,
                    null, null, null, null, null, null,
                    "Add the area so the price can be compared per square foot.");
        }

        Comparables set = comparablesFor(criteria);
        if (set.scope() == ComparableScope.INSUFFICIENT) {
            return new PricePosition(listing.id(), listing.pricePerSqft(), set.scope(), set.values().length,
                    null, null, null, null, null, null,
                    "Not enough comparable listings nearby to say yet.");
        }

        double[] values = set.values();
        double yours = listing.pricePerSqft().doubleValue();
        double median = MarketMath.median(values);
        PriceBand band = MarketMath.band(yours, median);
        double percentile = MarketMath.percentileRank(values, yours);

        return new PricePosition(
                listing.id(),
                listing.pricePerSqft(),
                set.scope(),
                values.length,
                MarketMath.money(MarketMath.percentile(values, 25)),
                MarketMath.money(median),
                MarketMath.money(MarketMath.percentile(values, 75)),
                MarketMath.oneDecimal(percentile),
                band,
                MarketMath.oneDecimal((yours - median) * 100.0 / median),
                positionVerdict(band, set.scope(), values.length));
    }

    /**
     * A suggested asking-price range for a listing that does not exist yet:
     * the interquartile range of comparables' price per sqft, times the area.
     *
     * <p>Interquartile on purpose: the outer quarters are where the outliers
     * live (the penthouse, the distress sale), and a suggestion anchored on
     * them would mislead more sellers than it helped.
     */
    public PriceEstimate estimate(String city, UUID localityId, String propertyType, Short bedrooms,
            String listingType, int areaSqft) {
        // Bedrooms left out means "any": a seller drafting a plot listing has
        // none to give, and should still get a figure.
        Criteria criteria = new Criteria(city, localityId, listingType, propertyType, bedrooms,
                bedrooms == null, null);
        Comparables set = comparablesFor(criteria);
        if (set.scope() == ComparableScope.INSUFFICIENT) {
            return new PriceEstimate(set.scope(), set.values().length, areaSqft,
                    null, null, null, null, null, null);
        }

        double[] values = set.values();
        double p25 = MarketMath.percentile(values, 25);
        double median = MarketMath.median(values);
        double p75 = MarketMath.percentile(values, 75);
        return new PriceEstimate(set.scope(), values.length, areaSqft,
                MarketMath.money(p25 * areaSqft),
                MarketMath.money(median * areaSqft),
                MarketMath.money(p75 * areaSqft),
                MarketMath.money(p25),
                MarketMath.money(median),
                MarketMath.money(p75));
    }

    private Comparables comparablesFor(Criteria criteria) {
        double[] locality = MarketMath.sorted(comparables.pricePerSqftInLocality(criteria));
        if (locality.length >= MINIMUM_LOCALITY_SAMPLE) {
            return new Comparables(ComparableScope.LOCALITY, locality);
        }
        double[] city = MarketMath.sorted(comparables.pricePerSqftInCity(criteria));
        if (city.length >= MINIMUM_SAMPLE) {
            return new Comparables(ComparableScope.CITY, city);
        }
        // Report the larger of the two so "2 comparables" is not shown as 0.
        return new Comparables(ComparableScope.INSUFFICIENT, city.length >= locality.length ? city : locality);
    }

    private record Comparables(ComparableScope scope, double[] values) {
    }

    /** Plain language, because a percentile alone is not advice. */
    static String verdict(Integer position, long comparables) {
        if (position == null) {
            return "Not enough comparable listings nearby to say yet.";
        }
        String basis = " against %d comparable listing%s nearby."
                .formatted(comparables, comparables == 1 ? "" : "s");

        if (position >= 80) {
            return "Priced above most similar listings" + basis
                    + " Expect fewer enquiries unless the photos and description justify it.";
        }
        if (position >= 60) {
            return "Priced a little above the middle of the market" + basis;
        }
        if (position >= 40) {
            return "Priced around the middle of the market" + basis;
        }
        if (position >= 20) {
            return "Priced below the middle of the market" + basis
                    + " That should draw enquiries.";
        }
        return "Among the cheapest similar listings" + basis
                + " Worth checking the price is right.";
    }

    static String positionVerdict(PriceBand band, ComparableScope scope, long count) {
        String basis = " %d comparable listing%s %s".formatted(count, count == 1 ? "" : "s",
                scope == ComparableScope.LOCALITY ? "in your locality" : "across the city");
        return switch (band) {
            case BELOW_MARKET -> "Cheaper per sq ft than the median of" + basis + ". That should draw enquiries.";
            case AT_MARKET -> "In line with the median per sq ft of" + basis + ".";
            case ABOVE_MARKET -> "Dearer per sq ft than the median of" + basis
                    + ". Expect fewer enquiries unless the listing justifies it.";
        };
    }
}
