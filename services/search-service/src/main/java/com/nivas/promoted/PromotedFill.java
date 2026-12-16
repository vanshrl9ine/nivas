package com.nivas.promoted;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Who gets which promoted slot on one response (PL-6, PL-7; §A4.4). Pure, so
 * the rules are tested without Elasticsearch or monetization.
 *
 * <ul>
 * <li>{@code top}: LOCALITY_TOP first, then SEARCH_TOP, each shuffled,
 * de-duplicated by listing, at most 3.</li>
 * <li>{@code sidebar}: the first SEARCH_SIDEBAR listing (shuffled) not already
 * in {@code top}.</li>
 * <li>{@code rail}: up to 2 SIMILAR_RAIL listings, shuffled.</li>
 * </ul>
 *
 * A listing appears at most once across the response. Every input is already
 * eligible: nothing here fills a slot with something that did not match.
 */
public final class PromotedFill {

    public static final int TOP_MAX = 3;
    public static final int SIDEBAR_MAX = 1;
    public static final int RAIL_MAX = 2;

    /** One eligible placement: a listing holding a slot on a surface in a scope. */
    public record Candidate(String surface, UUID placementId, UUID listingId, String scopeKey) {
    }

    public record Filled(List<Candidate> top, List<Candidate> sidebar, List<Candidate> rail) {

        public static final Filled EMPTY = new Filled(List.of(), List.of(), List.of());
    }

    private PromotedFill() {
    }

    public static Filled fill(List<Candidate> localityTop, List<Candidate> searchTop, List<Candidate> sidebar,
            List<Candidate> rail, RandomGenerator random) {
        Set<UUID> shown = new HashSet<>();

        List<Candidate> top = new ArrayList<>();
        for (List<Candidate> surface : List.of(localityTop, searchTop)) {
            for (Candidate candidate : shuffled(surface, random)) {
                if (top.size() < TOP_MAX && shown.add(candidate.listingId())) {
                    top.add(candidate);
                }
            }
        }

        List<Candidate> side = new ArrayList<>();
        for (Candidate candidate : shuffled(sidebar, random)) {
            if (side.size() < SIDEBAR_MAX && shown.add(candidate.listingId())) {
                side.add(candidate);
            }
        }

        List<Candidate> similar = new ArrayList<>();
        for (Candidate candidate : shuffled(rail, random)) {
            if (similar.size() < RAIL_MAX && shown.add(candidate.listingId())) {
                similar.add(candidate);
            }
        }
        return new Filled(List.copyOf(top), List.copyOf(side), List.copyOf(similar));
    }

    /** Fisher–Yates on a copy: every order equally likely, the input untouched. */
    public static <T> List<T> shuffled(List<T> items, RandomGenerator random) {
        List<T> copy = new ArrayList<>(items);
        for (int i = copy.size() - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            T swap = copy.get(i);
            copy.set(i, copy.get(j));
            copy.set(j, swap);
        }
        return copy;
    }
}
