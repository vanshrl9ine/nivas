package com.nivas.contracts.listing;

/**
 * Which way the main entrance faces.
 *
 * <p>Matters to a large share of Indian buyers for vastu reasons, and to
 * everyone else for light and heat. Nullable on the listing: many sellers do not
 * know, and a guessed direction is worse than an absent one.
 */
public enum Facing {

    NORTH,
    NORTH_EAST,
    EAST,
    SOUTH_EAST,
    SOUTH,
    SOUTH_WEST,
    WEST,
    NORTH_WEST
}
