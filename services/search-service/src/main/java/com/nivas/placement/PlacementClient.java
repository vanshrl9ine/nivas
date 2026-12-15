package com.nivas.placement;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.nivas.client.ServiceClients;

/**
 * Reads live promoted inventory from monetization-service.
 *
 * <p>Promotion is the one thing on the home page that search does not own.
 * Fetched per request (it changes daily and is cheap) through the circuit
 * breaker, and on any failure the page renders without the promoted rails:
 * an advertiser losing a few minutes of exposure is bad, a home page that
 * errors because billing is slow is much worse.
 */
@Component
public class PlacementClient {

    public static final String NATIONAL_HOME_HERO = "NATIONAL_HOME_HERO";
    public static final String CITY_HOME_HERO = "CITY_HOME_HERO";
    public static final String CITY_HOME_FEATURED = "CITY_HOME_FEATURED";

    private final ServiceClients clients;

    public PlacementClient(ServiceClients clients) {
        this.clients = clients;
    }

    public LivePlacements live(String surface, String scope) {
        LivePlacements none = new LivePlacements(surface, scope, List.of(), false);
        return clients.callOrFallback("monetization", () -> {
            LivePlacements result = clients.forService("monetization").get()
                    .uri(b -> {
                        b.path("/internal/placements/live").queryParam("surface", surface);
                        if (scope != null && !scope.isBlank()) {
                            b.queryParam("scope", scope);
                        }
                        return b.build();
                    })
                    .retrieve()
                    .body(LivePlacements.class);
            return result == null ? none : result;
        }, () -> none);
    }

    public record LivePlacements(String surface, String scope, List<UUID> listingIds, boolean takenOver) {

        public LivePlacements {
            listingIds = listingIds == null ? List.of() : List.copyOf(listingIds);
        }
    }
}
