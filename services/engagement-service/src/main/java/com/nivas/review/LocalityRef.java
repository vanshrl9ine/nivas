package com.nivas.review;

import java.util.UUID;

/**
 * A locality as listing-service describes it ({@code GET /internal/localities/{slug}}).
 *
 * <p>Same shape as the monolith's {@code LocalityResponse}, so the locality page's
 * {@code locality} block is unchanged for clients.
 */
public record LocalityRef(UUID id, String slug, String name, String city, String state, Double latitude,
        Double longitude) {
}
