package com.nivas.searchclient;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * search-service's {@code POST /internal/search/promoted} (§3.10, BE2-15), the
 * ALERT_EMAIL part only. Unknown fields are ignored, so search may add more.
 */
public final class PromotedDtos {

    private PromotedDtos() {
    }

    /** Surfaces is always {@code ["ALERT_EMAIL"]} from here. */
    public record PromotedRequest(List<String> surfaces, Object criteria, List<UUID> excludeListingIds,
            UUID excludeOwnerId) {
    }

    /** The listing as search returns it: the public summary, with ref and slug and no seller contact. */
    public record PromotedListing(String id, String ref, String slug, String title, String listingType,
            BigDecimal price, Short bedrooms, String localityName, String city, String coverImageUrl,
            String propertyType) {
    }

    public record PromotedItem(String surface, Integer position, String creativeSlot, String placementId,
            String emailToken, String inAppToken, PromotedListing listing) {
    }

    public record PromotedResponse(List<PromotedItem> alert) {
    }
}
