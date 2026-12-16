package com.nivas.review;

import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.NotFoundException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.config.CacheNames;

/**
 * Resolves a locality slug through listing-service, which owns localities.
 *
 * <p>A sync call rather than a replica because localities change rarely and are
 * looked up by slug from a URL; an hour's cache (see {@code nivas.cache.ttls})
 * makes the call rare in practice. Only answers are cached — a failure or a 404
 * throws, and Spring does not cache exceptions — so a listing-service outage
 * does not get remembered for an hour.
 *
 * <p>No fallback: a review must be attached to a locality that exists, so when
 * listing-service cannot say, the honest answer is 503, not a guess.
 */
@Component
public class LocalityClient {

    static final String SERVICE = "listing";

    private final ServiceClients clients;

    public LocalityClient(ServiceClients clients) {
        this.clients = clients;
    }

    @Cacheable(cacheNames = CacheNames.LOCALITY_REFS, key = "#slug")
    public LocalityRef require(String slug) {
        try {
            LocalityRef locality = clients.call(SERVICE, () -> clients.forService(SERVICE).get()
                    .uri("/internal/localities/{slug}", slug)
                    .retrieve()
                    .body(LocalityRef.class));
            if (locality == null) {
                throw NotFoundException.of("Locality", slug);
            }
            return locality;
        } catch (HttpClientErrorException.NotFound ex) {
            throw NotFoundException.of("Locality", slug);
        } catch (NotFoundException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ServiceUnavailableException("Locality details are unavailable right now. Try again shortly.");
        }
    }
}
