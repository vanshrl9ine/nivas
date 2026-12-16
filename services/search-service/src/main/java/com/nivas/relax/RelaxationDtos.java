package com.nivas.relax;

import java.math.BigDecimal;
import java.util.List;

/** {@code GET /api/v1/search/relaxations} (backlog §3.12, F-18). */
public final class RelaxationDtos {

    private RelaxationDtos() {
    }

    /**
     * @param total           what the search as given finds
     * @param removeFilters   one chip per filter whose removal finds more homes; {@code param} is the query
     *                        parameter to drop
     * @param widenBudget     {@code maxPrice} 20 % higher, or null without a budget or when it finds no more
     * @param nearbyLocalities the same search in the nearest localities that have matches
     */
    public record Relaxations(long total, List<RemoveFilter> removeFilters, WidenBudget widenBudget,
            List<NearbyCount> nearbyLocalities) {
    }

    public record RemoveFilter(String param, String label, long count) {
    }

    public record WidenBudget(BigDecimal maxPrice, long count) {
    }

    public record NearbyCount(String slug, String urlSlug, String name, long count) {
    }
}
