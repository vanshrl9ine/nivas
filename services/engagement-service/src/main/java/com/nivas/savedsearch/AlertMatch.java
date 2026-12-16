package com.nivas.savedsearch;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * One listing named in an alert: what the email card shows. Built from the
 * listing replica (instant alerts) or from search's summary (the sweep and the
 * digests); {@link AlertComposer} fills the public {@code ref} from the replica
 * when the summary lacks it.
 */
public record AlertMatch(UUID listingId, String title, BigDecimal price, String localityName, String city,
        Short bedrooms, String listingType, String coverImageUrl, BigDecimal priceDropPercent, String ref) {

    /** The few fields older callers had. */
    public AlertMatch(UUID listingId, String title, BigDecimal price, String localityName, String city) {
        this(listingId, title, price, localityName, city, null, null, null, null, null);
    }

    /** Priced below its recent peak: shown as "Price reduced" rather than "New". */
    public boolean priceReduced() {
        return priceDropPercent != null && priceDropPercent.signum() > 0;
    }
}
