package com.nivas.contracts.listing;

/**
 * When a buyer can actually take possession.
 *
 * <p>The single biggest split in Indian property search: a buyer who needs to
 * move in next month and one buying an investment three years out are looking
 * at disjoint catalogues, and price comparisons across the two are meaningless.
 */
public enum PossessionStatus {

    /** Built, handed over, keys available now. */
    READY_TO_MOVE,

    /** Under construction with a stated completion date. */
    UNDER_CONSTRUCTION,

    /** Announced, sold off-plan, construction not meaningfully started. */
    NEW_LAUNCH;

    public boolean isImmediate() {
        return this == READY_TO_MOVE;
    }
}
