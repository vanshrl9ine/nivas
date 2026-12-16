package com.nivas.home.dto;

import java.util.List;

import com.nivas.search.dto.SearchDtos.PropertySummary;

public final class HomeDtos {

    private HomeDtos() {
    }

    /**
     * A home page, as a list of sections.
     *
     * <p>Sections rather than named fields so the layout is a server decision.
     * A takeover changes which sections exist, and a client rendering a fixed
     * set of slots could not express that without knowing about takeovers.
     */
    public record HomePage(
            /** The canonical city; null for the all-India page. */
            CityRef city,
            /**
             * True when one advertiser holds every hero slot for this city.
             * Clients use it to drop the usual chrome and give the page over.
             */
            boolean takeover,
            List<HomeSection> sections,
            /**
             * True when the places directory could not be reached and the city
             * was taken on trust. Not sent; the controller shortens the cache
             * lifetime so an unchecked page is not held by a CDN for long.
             */
            @com.fasterxml.jackson.annotation.JsonIgnore boolean unchecked) {

        public HomePage(CityRef city, boolean takeover, List<HomeSection> sections) {
            this(city, takeover, sections, false);
        }
    }

    /** {@code "city":{"slug":"bengaluru","name":"Bengaluru"}} (backlog §3.4). */
    public record CityRef(String slug, String name) {
    }

    public record HomeSection(
            String id,
            String title,
            /**
             * PROMOTED or ORGANIC.
             *
             * <p>Sent because paid placement has to be labelled as such. Burying
             * that distinction in the client is how a portal ends up presenting
             * advertising as an editorial recommendation.
             */
            String kind,
            List<PropertySummary> listings) {
    }
}
