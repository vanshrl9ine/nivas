package com.nivas.placement.domain;

import com.nivas.common.Slugs;

/**
 * The places a listing can be promoted into.
 *
 * <p>Mirrors the {@code placement_surfaces} reference table. Capacity is
 * deliberately *not* duplicated here: it is a commercial lever that should be
 * changeable without a deploy, so the database is the source of truth for it.
 *
 * <p>Each surface declares what its inventory is <em>partitioned by</em>. The
 * hero banner is one slot per city; the rail at the top of a locality is one set
 * of slots per locality; the slot inside alert emails is national and has
 * exactly one set. That partition key is what the exclusion constraint compares,
 * so getting it wrong either oversells inventory or makes it unsellable.
 *
 * <p>This was a {@code cityScoped} boolean until locality inventory arrived. A
 * boolean cannot express the question any more: the empty string would have had
 * to mean both "national" and "no city supplied", which are very different
 * things to a constraint that compares the key with {@code =}.
 */
public enum Surface {

    /** The single banner at the top of a city home page. */
    CITY_HOME_HERO(ScopeType.CITY),

    /** The featured rail on a city home page. */
    CITY_HOME_FEATURED(ScopeType.CITY),

    /** The rotating hero on the all-India home page. */
    NATIONAL_HOME_HERO(ScopeType.NONE),

    /** Promoted results above the organic hits, per city. */
    SEARCH_TOP(ScopeType.CITY),

    /**
     * Above organic results for one locality.
     *
     * <p>Far cheaper than a city and far better targeted: most buyers are
     * looking at two or three localities, not at a whole city.
     */
    LOCALITY_TOP(ScopeType.LOCALITY),

    /**
     * A slot in the "similar homes" rail shown on other listings in the city.
     *
     * <p>Reaches a buyer already looking at a comparable home, which is the
     * highest-intent moment on the site.
     */
    SIMILAR_RAIL(ScopeType.CITY),

    /** A panel beside search results for a city. */
    SEARCH_SIDEBAR(ScopeType.CITY),

    /**
     * One featured listing inside saved-search alert emails.
     *
     * <p>National, and the most intent-dense audience on the platform: people
     * who explicitly asked to be told when something new appears.
     */
    ALERT_EMAIL(ScopeType.NONE);

    /** What a surface's inventory is partitioned by. */
    public enum ScopeType {
        /** One set of slots for the whole platform. */
        NONE,
        /** One set of slots per city. */
        CITY,
        /** One set of slots per locality. */
        LOCALITY
    }

    private final ScopeType scopeType;

    Surface(ScopeType scopeType) {
        this.scopeType = scopeType;
    }

    public ScopeType getScopeType() {
        return scopeType;
    }

    /** National surfaces share one pool of slots; scoped surfaces have one pool each. */
    public boolean isScoped() {
        return scopeType != ScopeType.NONE;
    }

    /**
     * Normalises a caller's scope into the key stored on a placement row.
     *
     * <p>Empty string, not null, for national surfaces — the exclusion
     * constraint compares keys with {@code =}, and NULL is never equal to NULL,
     * which would silently let every national booking overlap every other.
     *
     * <p>Lowercased and trimmed for the same reason: "Bengaluru" and "bengaluru"
     * would otherwise be two different partitions and the same hero slot could
     * be sold twice.
     */
    public String scopeKey(String scope) {
        if (!isScoped()) {
            return "";
        }
        // Slugs, so "Bengaluru", " bengaluru " and "bengaluru" are one
        // partition, and so are "New Delhi" and "new-delhi" (BE2-14).
        return scope == null ? "" : Slugs.slugify(scope);
    }
}
