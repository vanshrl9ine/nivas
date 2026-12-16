package com.nivas.place;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Hidden;

/**
 * The whole registry for other services (search builds its city and locality
 * vocabulary from it). {@code /internal/**} needs a service token with
 * {@code scope=internal} and is not routed by the gateway.
 *
 * <p>{@code aliases} is an addition to §3.1, asked for by search so it can map
 * {@code bangalore} without a call to the resolver.
 */
@Hidden
@RestController
public class InternalPlacesController {

    private final PlaceDirectory places;

    public InternalPlacesController(PlaceDirectory places) {
        this.places = places;
    }

    public record InternalPlaces(long version, List<CityEntry> cities, List<LocalityEntry> localities,
            List<AliasEntry> aliases) {
    }

    public record CityEntry(String slug, String name, String state, boolean active) {
    }

    public record LocalityEntry(String slug, String urlSlug, String name, String citySlug, Double latitude,
            Double longitude) {
    }

    public record AliasEntry(String alias, String citySlug) {
    }

    @GetMapping("/internal/places")
    public InternalPlaces places() {
        PlaceDirectory.Snapshot snapshot = places.snapshot();
        return new InternalPlaces(snapshot.version(),
                snapshot.cities().stream()
                        .map(city -> new CityEntry(city.slug(), city.name(), city.state(), city.active()))
                        .toList(),
                snapshot.localities().stream()
                        .map(locality -> new LocalityEntry(locality.slug(), locality.urlSlug(), locality.name(),
                                locality.citySlug(), locality.latitude(), locality.longitude()))
                        .toList(),
                snapshot.aliases().stream()
                        .map(alias -> new AliasEntry(alias.alias(), alias.citySlug()))
                        .toList());
    }
}
