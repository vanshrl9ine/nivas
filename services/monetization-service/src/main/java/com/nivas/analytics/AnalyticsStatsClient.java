package com.nivas.analytics;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;

import com.nivas.client.ServiceClients;

/**
 * Reads delivery figures from analytics-service
 * ({@code GET /internal/analytics/placements/stats}, §3.11, BE2-16).
 *
 * <p>Figures are a convenience on the delivery report, never a reason for it
 * to fail: any error answers empty and the report says the figures are
 * temporarily unavailable.
 */
@Component
public class AnalyticsStatsClient {

    private static final Logger log = LoggerFactory.getLogger(AnalyticsStatsClient.class);
    static final String SERVICE = "analytics";
    /** analytics answers at most this many ids per call. */
    static final int MAX_IDS = 200;

    /** One placement's days, as analytics counts them (IST days, every day in the range). */
    public record PlacementStats(UUID placementId, List<DayStats> days) {
    }

    public record DayStats(LocalDate day, long impressions, long clicks, long leads, boolean eligible) {
    }

    private final ObjectProvider<ServiceClients> clients;

    public AnalyticsStatsClient(ObjectProvider<ServiceClients> clients) {
        this.clients = clients;
    }

    public Optional<List<PlacementStats>> stats(Collection<UUID> placementIds, LocalDate from, LocalDate to) {
        if (placementIds.isEmpty() || to.isBefore(from)) {
            return Optional.of(List.of());
        }
        ServiceClients serviceClients = clients.getIfAvailable();
        if (serviceClients == null) {
            return Optional.empty();
        }
        List<UUID> ids = List.copyOf(placementIds);
        List<PlacementStats> all = new ArrayList<>();
        try {
            for (int i = 0; i < ids.size(); i += MAX_IDS) {
                String chunk = ids.subList(i, Math.min(ids.size(), i + MAX_IDS)).stream()
                        .map(UUID::toString).collect(Collectors.joining(","));
                List<PlacementStats> page = serviceClients.call(SERVICE, () -> serviceClients.forService(SERVICE)
                        .get()
                        .uri(b -> b.path("/internal/analytics/placements/stats")
                                .queryParam("ids", chunk)
                                .queryParam("from", from)
                                .queryParam("to", to)
                                .build())
                        .retrieve()
                        .body(new ParameterizedTypeReference<List<PlacementStats>>() { }));
                if (page != null) {
                    all.addAll(page);
                }
            }
            return Optional.of(all);
        } catch (RuntimeException ex) {
            log.warn("Delivery figures unavailable from analytics-service: {}", ex.toString());
            return Optional.empty();
        }
    }
}
