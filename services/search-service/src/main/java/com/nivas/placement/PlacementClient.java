package com.nivas.placement;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceClientProperties;
import com.nivas.client.ServiceClients;
import com.nivas.client.ServiceTokenProvider;
import com.nivas.promoted.PromotedProperties;

/**
 * Reads live promoted inventory from monetization-service.
 *
 * <p>Promotion is the one thing on the home page that search does not own.
 * Fetched per request (it changes daily and is cheap) through the circuit
 * breaker, and on any failure the page renders without the promoted rails:
 * an advertiser losing a few minutes of exposure is bad, a home page that
 * errors because billing is slow is much worse.
 *
 * <p>Promoted serving on search pages ({@link #liveWithin}) has a much tighter
 * budget (§3.10: 300 ms) and its own HTTP client with that timeout, still
 * behind the same "monetization" breaker, so a slow billing service never
 * slows a search page.
 */
@Component
public class PlacementClient {

    public static final String NATIONAL_HOME_HERO = "NATIONAL_HOME_HERO";
    public static final String CITY_HOME_HERO = "CITY_HOME_HERO";
    public static final String CITY_HOME_FEATURED = "CITY_HOME_FEATURED";

    private static final String SERVICE = "monetization";

    private final ServiceClients clients;
    private final RestClient.Builder builder;
    private final ServiceClientProperties clientProperties;
    private final ServiceTokenProvider tokens;
    private final Duration promotedTimeout;
    private volatile RestClient promotedClient;

    public PlacementClient(ServiceClients clients, RestClient.Builder builder,
            ServiceClientProperties clientProperties, ServiceTokenProvider tokens, PromotedProperties promoted) {
        this.clients = clients;
        this.builder = builder;
        this.clientProperties = clientProperties;
        this.tokens = tokens;
        this.promotedTimeout = promoted.monetizationTimeout();
    }

    /** For the home pages: never throws, an empty answer on any failure. */
    public LivePlacements live(String surface, String scope) {
        LivePlacements none = new LivePlacements(surface, scope, List.of(), false);
        return clients.callOrFallback(SERVICE, () -> {
            LivePlacements result = fetch(clients.forService(SERVICE), surface, scope);
            return result == null ? none : result;
        }, () -> none);
    }

    /**
     * For promoted serving: the same read with the short timeout. Throws on any
     * failure (timeout, error status, open breaker) so the caller can tell
     * "nothing is live" from "could not ask" and fail open with a short cache.
     */
    public LivePlacements liveWithin(String surface, String scope) {
        LivePlacements result = clients.call(SERVICE, () -> fetch(promoted(), surface, scope));
        return result == null ? new LivePlacements(surface, scope, List.of(), false) : result;
    }

    private static LivePlacements fetch(RestClient client, String surface, String scope) {
        return client.get()
                .uri(b -> {
                    b.path("/internal/placements/live").queryParam("surface", surface);
                    if (scope != null && !scope.isBlank()) {
                        b.queryParam("scope", scope);
                    }
                    return b.build();
                })
                .retrieve()
                .body(LivePlacements.class);
    }

    private RestClient promoted() {
        RestClient client = promotedClient;
        if (client == null) {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(promotedTimeout);
            factory.setReadTimeout(promotedTimeout);
            client = builder.clone()
                    .baseUrl(clientProperties.serviceUrl(SERVICE))
                    .requestFactory(factory)
                    .requestInterceptor((request, body, execution) -> {
                        request.getHeaders().setBearerAuth(tokens.token());
                        var response = execution.execute(request, body);
                        if (response.getStatusCode().value() == 401) {
                            tokens.invalidate();
                        }
                        return response;
                    })
                    .build();
            promotedClient = client;
        }
        return client;
    }

    /**
     * {@code GET /internal/placements/live} (§3.10). {@code placements} names
     * each served slot (BE2-14); {@code listingIds} is the older, distinct view
     * of the same thing and stays for callers that only need ids.
     */
    public record LivePlacements(String surface, String scope, List<UUID> listingIds,
            List<LivePlacement> placements, boolean takenOver) {

        public LivePlacements {
            listingIds = listingIds == null ? List.of() : List.copyOf(listingIds);
            placements = placements == null ? List.of() : List.copyOf(placements);
        }

        public LivePlacements(String surface, String scope, List<UUID> listingIds, boolean takenOver) {
            this(surface, scope, listingIds, List.of(), takenOver);
        }
    }

    /** One sold slot served today. {@code endsOn} is exclusive, as monetization books it. */
    public record LivePlacement(UUID placementId, UUID listingId, int slotIndex, LocalDate endsOn) {
    }
}
