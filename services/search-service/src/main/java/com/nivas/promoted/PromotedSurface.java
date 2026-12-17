package com.nivas.promoted;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import com.nivas.web.SearchApiException;

/** The surfaces {@code GET /api/v1/search/promoted} serves (§3.10). */
public enum PromotedSurface {

    LOCALITY_TOP,
    SEARCH_TOP,
    SEARCH_SIDEBAR,
    SIMILAR_RAIL;

    /** Surfaces that exist but are served elsewhere: the home pages and alert emails. */
    private static final Set<String> SERVED_ELSEWHERE =
            Set.of("ALERT_EMAIL", "CITY_HOME_HERO", "CITY_HOME_FEATURED", "NATIONAL_HOME_HERO");

    /** {@code locality_top_2}: the slot a card was shown in, for the beacon and creative reporting. */
    public String creativeSlot(int position) {
        return creativeSlot(name(), position);
    }

    public static String creativeSlot(String surface, int position) {
        return surface.toLowerCase(Locale.ROOT) + "_" + position;
    }

    /**
     * Parses the comma-separated {@code surfaces} parameter. Unknown names and
     * surfaces served elsewhere are the caller's mistake (400), not an empty
     * answer, so a typo in the web shows up in development.
     */
    public static Set<PromotedSurface> parse(String surfaces) {
        if (surfaces == null || surfaces.isBlank()) {
            throw SearchApiException.invalidParameter("surfaces", "surfaces is required");
        }
        Set<PromotedSurface> parsed = EnumSet.noneOf(PromotedSurface.class);
        for (String raw : surfaces.split(",")) {
            String name = raw.trim();
            if (name.isEmpty()) {
                continue;
            }
            if (SERVED_ELSEWHERE.contains(name)) {
                throw SearchApiException.invalidParameter("surfaces", name + " is not served here");
            }
            try {
                parsed.add(PromotedSurface.valueOf(name));
            } catch (IllegalArgumentException ex) {
                throw SearchApiException.invalidParameter("surfaces", "'" + name + "' is not a surface");
            }
        }
        if (parsed.isEmpty()) {
            throw SearchApiException.invalidParameter("surfaces", "surfaces is required");
        }
        return parsed;
    }
}
