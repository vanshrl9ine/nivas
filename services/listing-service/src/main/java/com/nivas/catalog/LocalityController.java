package com.nivas.catalog;

import java.util.List;

import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.catalog.dto.PropertyDtos.LocalityResponse;
import com.nivas.place.PlaceCaching;
import com.nivas.place.PlaceDirectory;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;

/**
 * Locality reference data for filters and the location box.
 *
 * <p>The city list and a city's localities come from the in-memory
 * {@link PlaceDirectory}, so they need no Redis cache of their own, and carry
 * the same one-hour public cache headers and registry-version ETag as
 * {@code /api/v1/places}.
 */
@RestController
@RequestMapping("/api/v1/localities")
@Tag(name = "Localities", description = "Reference data for location filters")
public class LocalityController {

    private static final int MAX_SUGGESTIONS = 10;

    private final LocalityRepository localityRepository;
    private final PlaceDirectory places;

    public LocalityController(LocalityRepository localityRepository, PlaceDirectory places) {
        this.localityRepository = localityRepository;
        this.places = places;
    }

    @GetMapping("/cities")
    @Operation(summary = "Names of the active registry cities, sorted")
    public ResponseEntity<List<String>> cities() {
        PlaceDirectory.Snapshot snapshot = places.snapshot();
        return PlaceCaching.ok(snapshot.version(), snapshot.cities().stream()
                .filter(PlaceDirectory.City::active)
                .map(PlaceDirectory.City::name)
                .toList());
    }

    @GetMapping
    @Operation(summary = "All localities in a city (by name, slug or alias, any case)")
    public ResponseEntity<List<LocalityResponse>> byCity(@RequestParam String city) {
        long version = places.version();
        return PlaceCaching.ok(version, places.localitiesIn(city).stream().map(LocalityResponse::from).toList());
    }

    /**
     * Type-ahead for the location box. Not cached server-side: the key space is
     * every prefix a user might type, so the hit rate would be poor and the
     * memory cost high. The trigram index makes the query cheap enough not to
     * need it. Browsers and the CDN may still keep an answer for an hour.
     */
    @GetMapping("/suggest")
    @Operation(summary = "Fuzzy locality suggestions for a partial name")
    public ResponseEntity<List<LocalityResponse>> suggest(
            @RequestParam @Size(min = 2, max = 60) String q,
            @RequestParam(required = false) String city) {
        long version = places.version();
        // The city filter matches the stored canonical name; accept a slug or alias as well.
        String cityName = city == null || city.isBlank() ? null
                : places.findActiveCity(city).map(PlaceDirectory.City::name).orElse(city);
        return PlaceCaching.ok(version, localityRepository
                .searchByName(q.trim(), cityName, PageRequest.of(0, MAX_SUGGESTIONS)).stream()
                .map(LocalityResponse::from)
                .toList());
    }
}
