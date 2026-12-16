package com.nivas.place;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nivas.common.Slugs;
import com.nivas.place.PlaceDirectory.City;
import com.nivas.place.PlaceDirectory.Locality;
import com.nivas.place.PlaceDirectory.Resolution;
import com.nivas.place.PlaceProblems.InvalidParameter;
import com.nivas.place.PlaceProblems.PlaceNotFound;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** The public places API (§3.1): the city list and the URL resolver. */
@RestController
@RequestMapping("/api/v1/places")
@Tag(name = "Places", description = "Cities, localities and their URL names")
public class PlacesController {

    /** Longer input is not a place name; it is not echoed back either. */
    private static final int MAX_INPUT = 120;

    private final PlaceDirectory places;

    public PlacesController(PlaceDirectory places) {
        this.places = places;
    }

    public record CityResponse(String slug, String name, String state, Double latitude, Double longitude,
            boolean active, List<String> pincodePrefixes) {

        static CityResponse from(City city) {
            // Pincode prefixes arrive with BE1-17; the field is in the contract already.
            return new CityResponse(city.slug(), city.name(), city.state(), city.latitude(), city.longitude(),
                    city.active(), List.of());
        }
    }

    /** {@code city} and {@code locality} are null-free objects; {@code locality} itself is null when not asked for. */
    public record ResolveResponse(String state, CityView city, LocalityView locality) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CityView(String slug, String name, String state, Double latitude, Double longitude) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LocalityView(String slug, String urlSlug, String name, Double latitude, Double longitude) {
    }

    @GetMapping("/cities")
    @Operation(summary = "Active cities, sorted by name")
    public ResponseEntity<List<CityResponse>> cities() {
        PlaceDirectory.Snapshot snapshot = places.snapshot();
        List<CityResponse> body = snapshot.cities().stream().filter(City::active).map(CityResponse::from).toList();
        return PlaceCaching.ok(snapshot.version(), body);
    }

    @GetMapping("/resolve")
    @Operation(summary = "Resolve a city and optional locality as a URL names them: OK, MOVED or 404")
    public ResponseEntity<ResolveResponse> resolve(@RequestParam(required = false) String city,
            @RequestParam(required = false) String locality) {
        if (city == null || city.isBlank()) {
            throw new InvalidParameter("city is required");
        }
        if (city.length() > MAX_INPUT || (locality != null && locality.length() > MAX_INPUT)) {
            throw new InvalidParameter("city and locality are at most " + MAX_INPUT + " characters");
        }
        long version = places.version();
        Resolution resolution = places.resolve(city, locality).orElseThrow(() -> notFound(city, locality));
        return PlaceCaching.ok(version, resolution.moved() ? moved(resolution) : found(resolution));
    }

    private PlaceNotFound notFound(String city, String locality) {
        boolean cityKnown = locality != null && !locality.isBlank() && places.resolve(city, null).isPresent();
        if (cityKnown) {
            String cityName = places.resolve(city, null).get().city().name();
            return new PlaceNotFound("No locality called " + Slugs.slugify(locality) + " in " + cityName);
        }
        return new PlaceNotFound("No city called " + Slugs.slugify(city));
    }

    private static ResolveResponse found(Resolution resolution) {
        City city = resolution.city();
        Locality locality = resolution.locality();
        return new ResolveResponse("OK",
                new CityView(city.slug(), city.name(), city.state(), city.latitude(), city.longitude()),
                locality == null ? null : new LocalityView(locality.slug(), locality.urlSlug(), locality.name(),
                        locality.latitude(), locality.longitude()));
    }

    private static ResolveResponse moved(Resolution resolution) {
        Locality locality = resolution.locality();
        return new ResolveResponse("MOVED",
                new CityView(resolution.city().slug(), null, null, null, null),
                locality == null ? null : new LocalityView(null, locality.urlSlug(), null, null, null));
    }
}
