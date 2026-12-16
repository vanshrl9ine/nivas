package com.nivas.placement.domain;

public enum PlacementStatus {

    /**
     * Holding a slot. The exclusion constraint on placements only applies to
     * rows in this status, so cancelling one genuinely frees the inventory for
     * somebody else to buy.
     */
    ACTIVE,

    /** The hold of an order that was never paid, given back. */
    CANCELLED,

    /** Its period has passed. */
    EXPIRED,

    /**
     * Ended early, on {@code releasedOn}: the listing closed or an admin
     * cancelled it (BE2-04). The slot is on sale again from that day, and a paid
     * booking gets a credit note for the days not delivered.
     */
    RELEASED,

    /**
     * Its buyer moved it to another of their listings on {@code movedOn}
     * (BE2-20). The slot continues in a new ACTIVE row that points back here.
     */
    MOVED
}
