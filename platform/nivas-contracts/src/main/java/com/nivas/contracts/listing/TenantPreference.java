package com.nivas.contracts.listing;

import java.util.Set;

/**
 * Who a landlord will rent to.
 *
 * <p>Stated openly by landlords on every Indian portal, so modelling it is the
 * difference between a search that works and one that wastes both sides' time
 * on enquiries that were never going to be accepted.
 */
public enum TenantPreference {

    ANY,
    FAMILY,
    BACHELORS,
    COMPANY;

    /**
     * The values a searcher of this type should see.
     *
     * <p>Asymmetric on purpose: a listing open to {@code ANY} matches every
     * searcher, but a searcher who says {@code ANY} is expressing no preference
     * and should see everything rather than only the listings that also said
     * "any".
     */
    public Set<TenantPreference> matchable() {
        return this == ANY ? Set.of(values()) : Set.of(ANY, this);
    }
}
