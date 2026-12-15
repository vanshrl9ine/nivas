package com.nivas.localities;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.nivas.client.ServiceClients;

/**
 * The locality vocabulary (names, slugs, cities), held in memory.
 *
 * <p>Localities belong to listing-service. The query parser needs all of them on
 * every assistant request, so a network call per request is out; this keeps a
 * copy and refreshes it every few minutes. If listing-service is down the last
 * good copy keeps serving — localities change on release cadence, so a stale
 * list is far better than a failed search. Until the first load succeeds the
 * list is empty and the parser simply recognises fewer place names.
 */
@Component
public class LocalityDirectory {

    private static final Logger log = LoggerFactory.getLogger(LocalityDirectory.class);

    private final ServiceClients clients;
    private final AtomicReference<List<Entry>> entries = new AtomicReference<>(List.of());

    public LocalityDirectory(ServiceClients clients) {
        this.clients = clients;
    }

    public List<Entry> all() {
        return entries.get();
    }

    public List<String> cities() {
        return entries.get().stream().map(Entry::city).distinct().sorted(Comparator.naturalOrder()).toList();
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelayString = "${nivas.search.locality-refresh:PT5M}", initialDelayString = "PT5M")
    public void refresh() {
        try {
            List<Entry> loaded = clients.call("listing", () -> clients.forService("listing").get()
                    .uri("/internal/localities")
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<Entry>>() {
                    }));
            if (loaded != null && !loaded.isEmpty()) {
                entries.set(List.copyOf(loaded));
                log.debug("Locality directory refreshed: {} localities", loaded.size());
            }
        } catch (RuntimeException e) {
            log.warn("Could not refresh localities from listing-service; keeping {} cached: {}",
                    entries.get().size(), e.toString());
        }
    }

    /** Test and bootstrap hook. */
    public void replace(List<Entry> replacement) {
        entries.set(List.copyOf(replacement));
    }

    public record Entry(String slug, String name, String city) {
    }
}
