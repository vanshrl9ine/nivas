package com.nivas.stats;

import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.places.PlacesClient;
import com.nivas.stats.StatsDtos.NearbyLocality;
import com.nivas.stats.StatsDtos.PlaceStats;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * "At a glance" numbers for city and locality pages, and the localities around
 * one (F-20, backlog §3.12). Public and cacheable: the figures move slowly and
 * every visitor of a page sees the same ones.
 */
@RestController
@RequestMapping("/api/v1/search")
@Tag(name = "Place statistics", description = "Live-listing figures for city and locality pages")
public class PlaceStatsController {

    static final String STATS_CACHE = "public, max-age=600";
    static final String NEARBY_CACHE = "public, max-age=3600";
    /** When the places directory could not be consulted yet. */
    static final String UNCHECKED_CACHE = "public, max-age=10";

    private final PlaceStatsService stats;
    private final PlacesClient places;

    public PlaceStatsController(PlaceStatsService stats, PlacesClient places) {
        this.stats = stats;
        this.places = places;
    }

    @GetMapping("/stats")
    @Operation(summary = "Live listing counts, median rent by BHK, sale price range and type mix for a city "
            + "or locality; 404 place_not_found for an unknown place")
    public ResponseEntity<PlaceStats> stats(@RequestParam(required = false) @Size(max = 80) String citySlug,
            @RequestParam(required = false) @Size(max = 120) String localitySlug) {
        PlaceStatsService.Place place = stats.resolve(citySlug, localitySlug);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, place.unchecked() ? UNCHECKED_CACHE : STATS_CACHE)
                .body(stats.stats(place));
    }

    @GetMapping("/nearby-localities")
    @Operation(summary = "The closest localities in the same city, by centroid, with live listing counts; "
            + "404 place_not_found for an unknown locality")
    public ResponseEntity<List<NearbyLocality>> nearby(
            @RequestParam(required = false) @Size(max = 120) String localitySlug,
            @RequestParam(defaultValue = "" + PlaceStatsService.DEFAULT_NEARBY) @Min(1) int size) {
        if (!places.isLoaded()) {
            // Nothing to measure from: no centroids until the directory loads.
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, UNCHECKED_CACHE).body(List.of());
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, NEARBY_CACHE)
                .body(stats.nearby(localitySlug, size));
    }
}
