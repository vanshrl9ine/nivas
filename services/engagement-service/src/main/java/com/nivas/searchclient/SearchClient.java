package com.nivas.searchclient;

import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.searchclient.SearchDtos.SearchResponse;

/**
 * engagement-service's view of search-service's {@code POST /internal/search}.
 *
 * <p>The internal route rather than the public {@code GET /api/v1/search}: it takes
 * the request as a JSON body (exactly the stored criteria, no query-string
 * flattening), authenticates this service by its token, and is not subject to
 * the per-IP limit — an alert sweep would otherwise rate-limit itself.
 *
 * <p>Two flavours because the callers want different things from a failure. A
 * user pressing "run this saved search" should see an honest 503; the alert job
 * and the new-match badge should quietly try again later. Neither may let a
 * slow search-service hold their thread, which the platform client's timeouts
 * and breaker take care of.
 *
 * <p>The request is sent as whatever the caller has — usually a
 * {@link SearchDtos.SearchRequest}, sometimes a small map — because the JSON is
 * the contract, not this service's copy of the record.
 */
@Component
public class SearchClient {

    static final String SERVICE = "search";
    static final String PROMOTED_BREAKER = "search-promoted";

    private final ServiceClients clients;

    public SearchClient(ServiceClients clients) {
        this.clients = clients;
    }

    /** Fails with {@link ServiceUnavailableException} when search cannot answer. */
    public SearchResponse search(Object request) {
        try {
            return clients.call(SERVICE, () -> post(request));
        } catch (HttpClientErrorException.BadRequest ex) {
            // Stored criteria that search no longer accepts: the user's to fix,
            // not a reason to trip the breaker for everyone.
            throw new BadRequestException("Those search criteria are no longer valid. Edit and save them again.");
        } catch (RuntimeException ex) {
            throw new ServiceUnavailableException("Search is unavailable right now. Try again shortly.");
        }
    }

    /** Empty when search failed or the breaker is open; the caller decides what that means. */
    public Optional<SearchResponse> trySearch(Object request) {
        return Optional.ofNullable(clients.callOrFallback(SERVICE, () -> post(request), () -> null));
    }

    /**
     * The sponsored home for an alert, or empty when there is none or search
     * could not say (fail open: the alert goes without it). Its own breaker, so
     * a failing promoted endpoint never holds up organic alerts.
     */
    public Optional<PromotedDtos.PromotedResponse> tryPromoted(PromotedDtos.PromotedRequest request) {
        return Optional.ofNullable(clients.callOrFallback(PROMOTED_BREAKER, () -> clients.forService(SERVICE).post()
                .uri("/internal/search/promoted")
                .body(request)
                .retrieve()
                .body(PromotedDtos.PromotedResponse.class), () -> null));
    }

    private SearchResponse post(Object request) {
        return clients.forService(SERVICE).post()
                .uri("/internal/search")
                .body(request)
                .retrieve()
                .body(SearchResponse.class);
    }
}
