package com.nivas.places;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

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
 * <p>City aliases ({@code bangalore}, {@code gurgaon}) come with the directory
 * ({@code aliases}, an addition to §3.1 listing-service made for search), so
 * every city is resolved from memory: canonical slug, then name, then alias.
 * An input the loaded directory does not know is simply not a city; no other
 * service is asked (B2-W1-1), so walking random city strings costs nothing
 * but a map lookup.
 */
@Component
public class PlacesClient {

    private static final Logger log = LoggerFactory.getLogger(PlacesClient.class);

    private final ServiceClients clients;
    private final Clock clock;
    private final Duration refreshAfter;
    private final AtomicReference<Loaded> current = new AtomicReference<>();
    private final ReentrantLock refreshing = new ReentrantLock();

    public PlacesClient(ServiceClients clients, Clock clock,
            @Value("${nivas.search.places-refresh:PT5M}") Duration refreshAfter) {
        this.clients = clients;
        this.clock = clock;
        this.refreshAfter = refreshAfter;
    }

    /**
     * Loads the directory once the service is up, so the first request rarely
     * waits, and keeps it loaded: listing-service may start later than this
     * service, and the type-ahead only reads the copy in memory.
     */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelay = 15, initialDelay = 15, timeUnit = TimeUnit.SECONDS)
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
     * {@link #knownCity} without any network call, for the type-ahead: it must
     * not wait on another service while someone types. Empty before the first load.
     */
    public Optional<City> cachedKnownCity(String input) {
        return activeCity(current.get(), input);
    }

    /**
     * The active city this slug, name or alias denotes, from the directory.
     * For search filters, where an unknown city simply matches nothing.
     */
    public Optional<City> knownCity(String input) {
        return input == null || input.isBlank() ? Optional.empty() : activeCity(refreshIfStale(), input);
    }

    private static Optional<City> activeCity(Loaded loaded, String input) {
        String key = Slugs.slugify(input);
        if (loaded == null || key.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loaded.find(input.trim(), key)).filter(City::active);
    }

    /**
     * The canonical (global) slug of a locality given as its global slug
     * ({@code bengaluru-koramangala}) or, within {@code citySlug}, its URL slug
     * ({@code koramangala}); null when the loaded directory does not know it.
     * Before the directory has ever loaded, the input is taken as given.
     */
    public String canonicalLocality(String citySlug, String input) {
        String key = Slugs.slugify(input == null ? "" : input.trim());
        if (key.isEmpty()) {
            return null;
        }
        Loaded loaded = refreshIfStale();
        if (loaded == null) {
            return key;
        }
        Locality locality = findLocality(loaded, null, key);
        if (locality == null && citySlug != null) {
            locality = findLocality(loaded, citySlug, key);
        }
        return locality == null ? null : locality.slug();
    }

    /**
     * The locality this global slug ({@code bengaluru-koramangala}) or, within
     * {@code citySlug}, URL slug ({@code koramangala}) denotes. With a city given,
     * a global slug of another city's locality is not found. Empty when the
     * directory has never loaded, too: callers check {@link #isLoaded()}.
     */
    public Optional<Locality> locality(String citySlug, String input) {
        String key = Slugs.slugify(input == null ? "" : input.trim());
        Loaded loaded = key.isEmpty() ? null : refreshIfStale();
        if (loaded == null) {
            return Optional.empty();
        }
        Locality locality = findLocality(loaded, citySlug, key);
        if (locality != null && citySlug != null && !citySlug.equals(locality.citySlug())) {
            return Optional.empty();
        }
        return Optional.ofNullable(locality);
    }

    /** Every locality of this city in the directory as loaded (empty before the first load). */
    public List<Locality> localitiesOf(String citySlug) {
        Loaded loaded = refreshIfStale();
        if (loaded == null || citySlug == null) {
            return List.of();
        }
        return loaded.directory().localities().stream().filter(l -> citySlug.equals(l.citySlug())).toList();
    }

    /** Whether the directory has loaded at least once; until then places are taken on trust. */
    public boolean isLoaded() {
        return refreshIfStale() != null;
    }

    private static Locality findLocality(Loaded loaded, String citySlug, String key) {
        for (Locality locality : loaded.directory().localities()) {
            if (key.equals(locality.slug())) {
                return locality;
            }
        }
        if (citySlug == null) {
            return null;
        }
        for (Locality locality : loaded.directory().localities()) {
            if (citySlug.equals(locality.citySlug()) && key.equals(locality.urlSlug())) {
                return locality;
            }
        }
        return null;
    }

    /**
     * Resolves a city as a visitor or a link spelled it: slug, name or alias, in
     * any letter case, from the directory in memory. Unknown input is
     * NOT_FOUND once the directory has loaded; only while it has never loaded
     * (listing-service down since start) is a city taken on trust as
     * UNAVAILABLE.
     */
    public CityLookup resolveCity(String input) {
        String key = Slugs.slugify(input == null ? "" : input.trim());
        if (key.isEmpty()) {
            return CityLookup.notFound();
        }
        Loaded loaded = refreshIfStale();
        if (loaded == null) {
            log.warn("Places directory unavailable; city '{}' served unchecked", key);
            return CityLookup.unavailable(key);
        }
        City city = loaded.find(input.trim(), key);
        return city != null && city.active() ? CityLookup.found(city) : CityLookup.notFound();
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

    /** {@code GET /internal/places} (backlog §3.1, plus {@code aliases}). */
    public record Directory(long version, List<City> cities, List<Locality> localities, List<Alias> aliases) {

        public Directory {
            cities = cities == null ? List.of() : List.copyOf(cities);
            localities = localities == null ? List.of() : List.copyOf(localities);
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }

        public Directory(long version, List<City> cities, List<Locality> localities) {
            this(version, cities, localities, List.of());
        }
    }

    /** An old or popular spelling of a city ({@code bangalore} → {@code bengaluru}). */
    public record Alias(String alias, String citySlug) {
    }

    public record City(String slug, String name, String state, boolean active) {
    }

    public record Locality(String slug, String urlSlug, String name, String citySlug, Double latitude,
            Double longitude) {
    }

    record Loaded(Directory directory, Instant loadedAt, Map<String, City> bySlug, Map<String, City> byName,
            Map<String, City> byAlias) {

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
            Map<String, City> byAlias = new HashMap<>();
            for (Alias alias : directory.aliases()) {
                City city = alias.alias() == null || alias.citySlug() == null ? null
                        : bySlug.get(alias.citySlug().toLowerCase(Locale.ROOT));
                if (city != null) {
                    byAlias.putIfAbsent(Slugs.slugify(alias.alias()), city);
                }
            }
            return new Loaded(directory, at, Map.copyOf(bySlug), Map.copyOf(byName), Map.copyOf(byAlias));
        }

        /** Same data, but considered fresh only until a short retry pause has passed. */
        Loaded retryAfter(Instant now, Duration refreshAfter) {
            Duration pause = refreshAfter.compareTo(Duration.ofSeconds(30)) < 0 ? refreshAfter : Duration.ofSeconds(30);
            return new Loaded(directory, now.minus(refreshAfter).plus(pause), bySlug, byName, byAlias);
        }

        City find(String raw, String slugKey) {
            City city = bySlug.get(slugKey);
            if (city == null) {
                city = byName.get(raw.toLowerCase(Locale.ROOT));
            }
            if (city == null) {
                city = byName.get(slugKey);
            }
            if (city == null) {
                city = byAlias.get(slugKey);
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
            /** The directory has never loaded; {@link #city()} is a best guess. */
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
