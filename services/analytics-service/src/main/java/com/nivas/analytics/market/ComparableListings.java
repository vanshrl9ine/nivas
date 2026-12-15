package com.nivas.analytics.market;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Loads the prices of comparable live listings from {@code listing_facts}.
 *
 * <p>Raw values rather than SQL aggregates, because the percentile rank of one
 * listing inside the set needs the whole distribution, and {@link MarketMath}
 * is where that arithmetic is tested.
 */
@Repository
public class ComparableListings {

    /**
     * Upper bound on rows read for one figure. A city-wide set of 2 BHK flats
     * can be large; a few thousand values already pin the quartiles down far
     * more tightly than a seller can act on.
     */
    static final int MAX_SAMPLE = 5_000;

    private final JdbcClient jdbc;

    public ComparableListings(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * What makes two listings comparable.
     *
     * <p>{@code listingType} is always part of it, even where the brief for a
     * panel only names city, locality, property type and bedrooms: rent per
     * square foot and sale price per square foot differ by two orders of
     * magnitude, and mixing them would make every figure meaningless.
     *
     * @param bedrooms      null with {@code anyBedrooms} means "do not filter";
     *                      null without it means "listings without a bedroom
     *                      count" (plots, commercial space)
     * @param excludeId     the listing being assessed, so it is never compared
     *                      against itself; null when drafting
     */
    public record Criteria(
            String city,
            UUID localityId,
            String listingType,
            String propertyType,
            Short bedrooms,
            boolean anyBedrooms,
            UUID excludeId) {
    }

    /** Price per sqft of ACTIVE listings in the same locality. Empty if no locality. */
    public List<BigDecimal> pricePerSqftInLocality(Criteria c) {
        if (c.localityId() == null) {
            return List.of();
        }
        return pricePerSqft(c, true);
    }

    /** Price per sqft of ACTIVE listings anywhere in the same city. Empty if no city. */
    public List<BigDecimal> pricePerSqftInCity(Criteria c) {
        if (c.city() == null || c.city().isBlank()) {
            return List.of();
        }
        return pricePerSqft(c, false);
    }

    /**
     * Total asking prices across the city, the basis of the original market
     * comparison panel (same city, listing type and bedrooms, any property
     * type), kept as it was in the monolith.
     */
    public List<BigDecimal> pricesInCity(String city, String listingType, Short bedrooms, UUID excludeId) {
        if (city == null || listingType == null) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT price FROM listing_facts
                WHERE status = 'ACTIVE' AND price IS NOT NULL
                  AND lower(city) = lower(:city) AND listing_type = :listingType
                """);
        List<Object[]> params = new ArrayList<>();
        params.add(new Object[] { "city", city });
        params.add(new Object[] { "listingType", listingType });
        if (bedrooms != null) {
            sql.append(" AND bedrooms = :bedrooms");
            params.add(new Object[] { "bedrooms", bedrooms });
        }
        if (excludeId != null) {
            sql.append(" AND listing_id <> :excludeId");
            params.add(new Object[] { "excludeId", excludeId });
        }
        sql.append(" LIMIT ").append(MAX_SAMPLE);
        return run(sql.toString(), params, "price");
    }

    private List<BigDecimal> pricePerSqft(Criteria c, boolean byLocality) {
        StringBuilder sql = new StringBuilder("""
                SELECT price_per_sqft FROM listing_facts
                WHERE status = 'ACTIVE' AND price_per_sqft IS NOT NULL AND price_per_sqft > 0
                  AND listing_type = :listingType AND property_type = :propertyType
                """);
        List<Object[]> params = new ArrayList<>();
        params.add(new Object[] { "listingType", c.listingType() });
        params.add(new Object[] { "propertyType", c.propertyType() });

        if (byLocality) {
            sql.append(" AND locality_id = :localityId");
            params.add(new Object[] { "localityId", c.localityId() });
        } else {
            sql.append(" AND lower(city) = lower(:city)");
            params.add(new Object[] { "city", c.city() });
        }

        if (c.bedrooms() != null) {
            sql.append(" AND bedrooms = :bedrooms");
            params.add(new Object[] { "bedrooms", c.bedrooms() });
        } else if (!c.anyBedrooms()) {
            sql.append(" AND bedrooms IS NULL");
        }

        if (c.excludeId() != null) {
            sql.append(" AND listing_id <> :excludeId");
            params.add(new Object[] { "excludeId", c.excludeId() });
        }
        sql.append(" LIMIT ").append(MAX_SAMPLE);
        return run(sql.toString(), params, "price_per_sqft");
    }

    private List<BigDecimal> run(String sql, List<Object[]> params, String column) {
        var spec = jdbc.sql(sql);
        for (Object[] param : params) {
            spec = spec.param((String) param[0], param[1]);
        }
        return spec.query((rs, rowNum) -> rs.getBigDecimal(column)).list();
    }
}
