package com.nivas.promoted;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nivas.search.dto.SearchDtos.PropertySummary;

/** Request and response shapes of promoted serving (§3.10). */
public final class PromotedDtos {

    private PromotedDtos() {
    }

    /** What the page was about; the same for every viewer. */
    public record Context(String citySlug, String localitySlug, String listingType) {

        public static final Context NONE = new Context(null, null, null);
    }

    public record PromotedItem(String surface, int position, String creativeSlot, UUID placementId,
            String impressionToken, PropertySummary listing) {
    }

    public record PromotedResponse(Context context, List<PromotedItem> top, List<PromotedItem> sidebar,
            List<PromotedItem> rail) {

        public static PromotedResponse empty(Context context) {
            return new PromotedResponse(context, List.of(), List.of(), List.of());
        }
    }

    /**
     * {@code POST /internal/search/promoted} (engagement, for alert emails).
     * {@code criteria} is the saved search as engagement stores it: the same
     * names as the {@code /api/v1/search} parameters.
     */
    public record InternalPromotedRequest(List<String> surfaces, Map<String, Object> criteria,
            List<UUID> excludeListingIds, UUID excludeOwnerId) {
    }

    public record AlertItem(String surface, int position, String creativeSlot, UUID placementId, String emailToken,
            String inAppToken, PropertySummary listing) {
    }

    public record InternalPromotedResponse(List<AlertItem> alert) {

        public static final InternalPromotedResponse NONE = new InternalPromotedResponse(List.of());
    }

    /** A response plus whether it is a fail-open answer (short cache). */
    public record Served<T>(T body, boolean degraded) {
    }
}
