package com.nivas.analytics.market;

/**
 * Which set of listings a market figure was computed against.
 *
 * <p>Returned with every figure, because "median of 40 listings in your
 * locality" and "median of 400 across the city" deserve different amounts of
 * trust, and the seller should be able to tell which one they are looking at.
 */
public enum ComparableScope {
    /** Same locality, property type, listing type and bedroom count. */
    LOCALITY,
    /** The locality had too few; same city instead, other filters unchanged. */
    CITY,
    /** Too few anywhere to say anything honest. */
    INSUFFICIENT
}
