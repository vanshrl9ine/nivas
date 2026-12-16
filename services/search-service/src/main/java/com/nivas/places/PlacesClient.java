package com.nivas.places;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.common.Slugs;

/**
 * The places directory (cities and localities) from listing-service, held in memory.
 *
 * <p>Reads {@code GET /internal/places} (backlog §3.1) and keeps the last good copy:
 * on any error the stale copy keeps serving, because a city list that is a few
 * minutes old is far better than a home page that fails while listing-service
 * restarts. The copy is refreshed lazily once it is older than
 * {@code nivas.search.places-refresh}; only one caller refreshes at a time and
 * the others keep using the copy they have.
 *
 * <p>City aliases ({@code bangalore}, {@code gurgaon}) are not part of the
 * internal directory, so an input the directory does not know is asked of
 * listing-service's public resolver ({@code GET /api/v1/places/resolve}); the
 * answers, positive and negative, are remembered for the refresh interval in a
 * bounded map (the input comes from a URL path, so it must not grow without
 * limit).
 */
@Component
public class PlacesClient {

    private static final Logger log = LoggerFactory.getLogger(PlacesClient.class);

    /** Upper bound on remembered resolver answers; the map is cleared when it is reached. */
    static final int MAX_REMEMBERED_ANSWERS = 1_000;

    private final ServiceClients clients;
    private final Clock clock;
    private final Duration refreshAfter;
    private final AtomicReference<Loaded> current = new AtomicReference<>();
    private final ReentrantLock refreshing = new ReentrantLock();
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();

    public PlacesClient(ServiceClients clients, Clock clock,
            @Value("${nivas.search.places-refresh:PT5M}") Duration refreshAfter) {
        this.clients = clients;
        this.clock = clock;
        this.refreshAfter = refreshAfter;
    }

    /** Loads the directory once the service is up, so the first request rarely waits. */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        refreshIfStale();
    }

    /**
     * The directory as last loaded, without any network call. Empty until the
     * first load succeeds. For the indexer, which must never wait on another
     * service.
     */
    public Optional<Directory> cached() {
        Loaded loaded = current.get();
        return loaded == null ? Optional.empty() : Optional.of(loaded.directory());
    }

    /** The cached city with this canonical slug, if the directory has been loaded and knows it. */
    public Optional<City> cachedCity(String slug) {
        Loaded loaded = current.get();
        if (loaded == null || slug == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(loaded.bySlug().get(slug.toLowerCase(Locale.ROOT)));
    }

    /**
     * The active city this slug or name denotes, from the directory alone (no
     * alias lookup, so no extra call per unknown input). For search filters,
     * where an unknown city simply matches nothing.
     */
    public Optional<City> knownCity(String input) {
        String key = Slugs.slugify(input == null ? "" : input.trim());
        Loaded loaded = key.isEmpty() ? null : refreshIfStale();
        if (loaded == null) {
            return Optional.empty();
        }
        City city = loaded.find(input.trim(), key);
        return city != null && city.active() ? Optional.of(city) : Optional.empty();
    }

    /**
     * Resolves a city as a visitor or a link spelled it: slug, name or alias, in
     * any letter case.
     */
    public CityLookup resolveCity(String input) {
        String key = Slugs.slugify(input == null ? "" : input.trim());
        if (key.isEmpty()) {
            return CityLookup.notFound();
        }
        Loaded loaded = refreshIfStale();
        if (loaded != null) {
            City direct = loaded.find(input.trim(), key);
            if (direct != null) {
                return direct.active() ? CityLookup.found(direct) : CityLookup.notFound();
            }
        }

        Answer remembered = answers.get(key);
        if (remembered != null && remembered.until().isAfter(clock.instant())) {
            return finish(remembered.canonicalSlug(), loaded);
        }

        try {
            String canonical = askResolver(key);
            remember(key, canonical);
            return finish(canonical, loaded);
        } catch (RuntimeException e) {
            if (loaded != null) {
                // The directory is current and does not know this spelling; only an
                // alias could still rescue it, and the resolver is unreachable.
                log.debug("Place resolver unreachable for '{}'; treating it as unknown: {}", key, e.toString());
                return CityLookup.notFound();
            }
            log.warn("Places directory and resolver both unavailable; city '{}' served unchecked: {}",
                    key, e.toString());
            return CityLookup.unavailable(key);
        }
    }

    private CityLookup finish(String canonicalSlug, Loaded loaded) {
        if (canonicalSlug == null) {
            return CityLookup.notFound();
        }
        City city = loaded == null ? null : loaded.bySlug().get(canonicalSlug);
        if (city != null) {
            return city.active() ? CityLookup.found(city) : CityLookup.notFound();
        }
        // The resolver knows it but our copy does not yet (a city added since the
        // last refresh). Use what the resolver said rather than 404 a real city.
        return CityLookup.found(new City(canonicalSlug, titleCase(canonicalSlug), null, true));
    }

    /** @return the canonical slug, or null when listing-service says there is no such city */
    private String askResolver(String key) {
        try {
            ResolveAnswer answer = clients.call("listing", () -> clients.forService("listing").get()
                    .uri(b -> b.path("/api/v1/places/resolve").queryParam("city", key).build())
                    .retrieve()
                    .body(ResolveAnswer.class));
            if (answer == null || answer.city() == null || answer.city().slug() == null) {
                return null;
            }
            return answer.city().slug().toLowerCase(Locale.ROOT);
        } catch (HttpClientErrorException e) {
            // 404 place_not_found and 400 invalid_parameter both mean "no such city".
            if (e.getStatusCode().is4xxClientError()) {
                return null;
            }
            throw e;
        }
    }

    private void remember(String key, String canonicalSlug) {
        if (answers.size() >= MAX_REMEMBERED_ANSWERS) {
            answers.clear();
        }
        answers.put(key, new Answer(canonicalSlug, clock.instant().plus(refreshAfter)));
    }

    /** Returns the current copy, refreshing it first when it is missing or old. */
    Loaded refreshIfStale() {
        Loaded loaded = current.get();
        if (loaded != null && loaded.loadedAt().plus(refreshAfter).isAfter(clock.instant())) {
            return loaded;
        }
        if (!refreshing.tryLock()) {
            return loaded;
        }
        try {
            Directory fetched = clients.call("listing", () -> clients.forService("listing").get()
                    .uri("/internal/places")
                    .retrieve()
                    .body(Directory.class));
            if (fetched != null && !fetched.cities().isEmpty()) {
                Loaded fresh = Loaded.of(fetched, clock.instant());
                current.set(fresh);
                answers.clear();
                return fresh;
            }
            return loaded;
        } catch (RuntimeException e) {
            log.warn("Could not refresh places from listing-service; keeping {}: {}",
                    loaded == null ? "nothing (none loaded yet)" : "version " + loaded.directory().version(),
                    e.toString());
            if (loaded != null) {
                // Try again after a short pause rather than on every request.
                current.compareAndSet(loaded, loaded.retryAfter(clock.instant(), refreshAfter));
            }
            return current.get();
        } finally {
            refreshing.unlock();
        }
    }

    /** Test hook: installs a directory as if it had just been loaded. */
    public void replace(Directory directory) {
        current.set(Loaded.of(directory, clock.instant()));
        answers.clear();
    }

    static String titleCase(String slug) {
        StringBuilder out = new StringBuilder(slug.length());
        boolean start = true;
        for (char ch : slug.toCharArray()) {
            if (ch == '-') {
                out.append(' ');
                start = true;
            } else {
                out.append(start ? Character.toUpperCase(ch) : ch);
                start = false;
            }
        }
        return out.toString();
    }

    // -- shapes ----------------------------------------------------------------

    /** {@code GET /internal/places} (backlog §3.1). */
    public record Directory(long version, List<City> cities, List<Locality> localities) {

        public Directory {
            cities = cities == null ? List.of() : List.copyOf(cities);
            localities = localities == null ? List.of() : List.copyOf(localities);
        }
    }

    public record City(String slug, String name, String state, boolean active) {
    }

    public record Locality(String slug, String urlSlug, String name, String citySlug, Double latitude,
            Double longitude) {
    }

    record ResolveAnswer(String state, ResolvedCity city) {
    }

    record ResolvedCity(String slug, String name) {
    }

    private record Answer(String canonicalSlug, Instant until) {
    }

    record Loaded(Directory directory, Instant loadedAt, Map<String, City> bySlug, Map<String, City> byName) {

        static Loaded of(Directory directory, Instant at) {
            Map<String, City> bySlug = new HashMap<>();
            Map<String, City> byName = new HashMap<>();
            for (City city : directory.cities()) {
                if (city.slug() != null) {
                    bySlug.put(city.slug().toLowerCase(Locale.ROOT), city);
                }
                if (city.name() != null) {
                    byName.put(city.name().trim().toLowerCase(Locale.ROOT), city);
                    byName.putIfAbsent(Slugs.slugify(city.name()), city);
                }
            }
            return new Loaded(directory, at, Map.copyOf(bySlug), Map.copyOf(byName));
        }

        /** Same data, but considered fresh only until a short retry pause has passed. */
        Loaded retryAfter(Instant now, Duration refreshAfter) {
            Duration pause = refreshAfter.compareTo(Duration.ofSeconds(30)) < 0 ? refreshAfter : Duration.ofSeconds(30);
            return new Loaded(directory, now.minus(refreshAfter).plus(pause), bySlug, byName);
        }

        City find(String raw, String slugKey) {
            City city = bySlug.get(slugKey);
            if (city == null) {
                city = byName.get(raw.toLowerCase(Locale.ROOT));
            }
            if (city == null) {
                city = byName.get(slugKey);
            }
            return city;
        }
    }

    /** The outcome of resolving a city. */
    public record CityLookup(Status status, City city) {

        public enum Status {
            /** An active city; {@link #city()} is canonical. */
            FOUND,
            /** Not an active city. */
            NOT_FOUND,
            /** Neither the directory nor the resolver could be reached; {@link #city()} is a best guess. */
            UNAVAILABLE
        }

        static CityLookup found(City city) {
            return new CityLookup(Status.FOUND, city);
        }

        static CityLookup notFound() {
            return new CityLookup(Status.NOT_FOUND, null);
        }

        static CityLookup unavailable(String slugKey) {
            return new CityLookup(Status.UNAVAILABLE, new City(slugKey, titleCase(slugKey), null, true));
        }
    }
}
