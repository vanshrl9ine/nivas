package com.nivas.place;

import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.common.Slugs;

/**
 * The places registry: cities, their localities, and the old or alternative
 * names that redirect to them.
 *
 * <p>Reference data of a few hundred rows that every listing write and every
 * places request reads, so the whole of it is held in memory as an immutable
 * {@link Snapshot}. Freshness costs one tiny query per refresh interval: the
 * snapshot is reloaded only when {@code place_reference.version} has moved,
 * which a database trigger bumps on any change to the three tables. The same
 * version is the ETag of the public places responses and the {@code version}
 * of {@code /internal/places}.
 *
 * <p>Lookups take what people type: any case, spaces or hyphens. Answers are
 * always canonical.
 */
@Component
public class PlaceDirectory {

    private static final Logger log = LoggerFactory.getLogger(PlaceDirectory.class);

    /**
     * A registry city. {@code active} cities are the ones listings and URLs may use.
     *
     * @param pincodePrefixes the first three digits of the PIN codes its listings
     *                        may use (F-14); empty means not checked
     */
    public record City(UUID id, String slug, String name, String state, Double latitude, Double longitude,
            boolean active, List<String> pincodePrefixes) {

        public City {
            pincodePrefixes = pincodePrefixes == null ? List.of() : List.copyOf(pincodePrefixes);
        }

        /** Whether a 6-digit PIN code may belong to this city; true when there is nothing to check against. */
        public boolean acceptsPincode(String pincode) {
            return pincode == null || pincode.isBlank() || pincodePrefixes.isEmpty()
                    || pincodePrefixes.stream().anyMatch(pincode.trim()::startsWith);
        }
    }

    /** A locality with its city's identifiers, so callers need no second lookup. */
    public record Locality(UUID id, String slug, String urlSlug, String name, UUID cityId, String citySlug,
            String cityName, String state, Double latitude, Double longitude) {
    }

    /** An alternative city slug, such as {@code bangalore} for {@code bengaluru}. */
    public record Alias(String alias, String citySlug) {
    }

    /**
     * What a place request names.
     *
     * @param city     the canonical city
     * @param locality the canonical locality, or null when none was asked for
     * @param moved    true when the request used an old or alternative name,
     *                 so the caller should redirect to the canonical one
     */
    public record Resolution(City city, Locality locality, boolean moved) {
    }

    /** Everything, as of one {@code version}. */
    public record Snapshot(long version, List<City> cities, List<Locality> localities, List<Alias> aliases,
            Map<String, City> citiesBySlug, Map<String, City> citiesByName, Map<UUID, City> citiesById,
            Map<String, City> cityRedirects, Map<UUID, Locality> localitiesById,
            Map<String, Locality> localitiesBySlug, Map<String, Locality> localitiesByUrl,
            Map<String, Locality> localityRedirects) {

        static Snapshot of(long version, List<City> cities, List<Locality> localities,
                List<Redirect> redirects) {
            Map<UUID, City> byId = index(cities, City::id);
            Map<UUID, Locality> localitiesById = index(localities, Locality::id);
            Map<String, City> cityRedirects = new HashMap<>();
            Map<String, Locality> localityRedirects = new HashMap<>();
            for (Redirect redirect : redirects) {
                if ("CITY".equals(redirect.kind()) && byId.containsKey(redirect.targetId())) {
                    cityRedirects.put(redirect.oldCitySlug(), byId.get(redirect.targetId()));
                } else if ("LOCALITY".equals(redirect.kind()) && localitiesById.containsKey(redirect.targetId())) {
                    localityRedirects.put(redirect.oldCitySlug() + "/" + redirect.oldSlug(),
                            localitiesById.get(redirect.targetId()));
                }
            }
            List<Alias> aliases = cityRedirects.entrySet().stream()
                    .map(entry -> new Alias(entry.getKey(), entry.getValue().slug()))
                    .sorted(Comparator.comparing(Alias::alias))
                    .toList();
            return new Snapshot(version,
                    cities.stream().sorted(Comparator.comparing(City::name)).toList(),
                    localities.stream().sorted(Comparator.comparing(Locality::citySlug)
                            .thenComparing(Locality::name)).toList(),
                    aliases,
                    index(cities, City::slug),
                    index(cities, city -> city.name().toLowerCase(Locale.ROOT)),
                    byId,
                    Map.copyOf(cityRedirects),
                    localitiesById,
                    index(localities, Locality::slug),
                    index(localities, locality -> locality.citySlug() + "/" + locality.urlSlug()),
                    Map.copyOf(localityRedirects));
        }

        private static <K, V> Map<K, V> index(List<V> values, Function<V, K> key) {
            return values.stream().collect(Collectors.toUnmodifiableMap(key, Function.identity(), (a, b) -> a));
        }
    }

    record Redirect(String kind, String oldCitySlug, String oldSlug, UUID targetId) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate readSnapshot;
    private final long refreshNanos;

    private volatile Snapshot current;
    private volatile long checkedAt;

    public PlaceDirectory(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            @Value("${nivas.places.refresh-interval:PT30S}") Duration refreshInterval) {
        this.jdbc = jdbc;
        this.readSnapshot = new TransactionTemplate(transactions);
        this.readSnapshot.setReadOnly(true);
        // One consistent view of the four tables, whatever commits meanwhile.
        this.readSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.refreshNanos = refreshInterval.toNanos();
    }

    /** The registry as of the latest version seen; reloads when it is older than the refresh interval. */
    public Snapshot snapshot() {
        Snapshot snapshot = current;
        if (snapshot != null && System.nanoTime() - checkedAt < refreshNanos) {
            return snapshot;
        }
        return refreshIfChanged();
    }

    /** Checks the version now and reloads if it moved. For writers and tests that need it at once. */
    public synchronized Snapshot refreshIfChanged() {
        Snapshot snapshot = current;
        try {
            Long version = jdbc.queryForObject("SELECT version FROM place_reference WHERE id = 1", Long.class);
            if (snapshot == null || !Objects.equals(version, snapshot.version())) {
                snapshot = load();
                current = snapshot;
            }
            checkedAt = System.nanoTime();
            return snapshot;
        } catch (DataAccessException e) {
            if (snapshot == null) {
                throw e;
            }
            // Reference data a few seconds stale beats failing every request.
            log.warn("Places registry refresh failed; serving version {}: {}", snapshot.version(), e.getMessage());
            checkedAt = System.nanoTime();
            return snapshot;
        }
    }

    public long version() {
        return snapshot().version();
    }

    /** Active cities, sorted by name. */
    public List<City> activeCities() {
        return snapshot().cities().stream().filter(City::active).toList();
    }

    /**
     * The active city a free-text value names: its slug, its name or an alias,
     * in any case. This is what listing writes validate {@code city} against.
     */
    public Optional<City> findActiveCity(String value) {
        Snapshot snapshot = snapshot();
        return Optional.ofNullable(city(snapshot, value))
                .or(() -> Optional.ofNullable(snapshot.cityRedirects().get(Slugs.slugify(value))))
                .filter(City::active);
    }

    public Optional<City> city(UUID id) {
        return Optional.ofNullable(snapshot().citiesById().get(id));
    }

    public Optional<Locality> locality(UUID id) {
        return Optional.ofNullable(snapshot().localitiesById().get(id));
    }

    /** The localities of a city named by slug, name or alias, sorted by name; empty if there is no such city. */
    public List<Locality> localitiesIn(String city) {
        return findActiveCity(city)
                .map(found -> snapshot().localities().stream()
                        .filter(locality -> locality.cityId().equals(found.id()))
                        .sorted(Comparator.comparing(Locality::name))
                        .toList())
                .orElse(List.of());
    }

    /**
     * Resolves a city (and optionally a locality inside it) as a URL names them.
     *
     * @param cityValue     required
     * @param localityValue optional; blank means "city only"
     * @return empty when either place is unknown, or the city is inactive
     */
    public Optional<Resolution> resolve(String cityValue, String localityValue) {
        Snapshot snapshot = snapshot();
        String cityKey = Slugs.slugify(cityValue);
        boolean moved = false;
        City city = city(snapshot, cityValue);
        if (city == null) {
            city = snapshot.cityRedirects().get(cityKey);
            moved = city != null;
        }
        if (city == null || !city.active()) {
            return Optional.empty();
        }
        if (localityValue == null || localityValue.isBlank()) {
            return Optional.of(new Resolution(city, null, moved));
        }

        String localityKey = Slugs.slugify(localityValue);
        City target = city;
        Locality locality = snapshot.localitiesByUrl().get(target.slug() + "/" + localityKey);
        if (locality == null) {
            // The global key (bengaluru-koramangala) or a renamed locality: both
            // name a real place, but not by its URL slug.
            locality = Optional.ofNullable(snapshot.localitiesBySlug().get(localityKey))
                    .or(() -> Optional.ofNullable(snapshot.localityRedirects().get(cityKey + "/" + localityKey)))
                    .or(() -> Optional.ofNullable(
                            snapshot.localityRedirects().get(target.slug() + "/" + localityKey)))
                    .orElse(null);
            if (locality == null || !locality.cityId().equals(target.id())) {
                return Optional.empty();
            }
            moved = true;
        }
        return Optional.of(new Resolution(city, locality, moved));
    }

    private static City city(Snapshot snapshot, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        City city = snapshot.citiesBySlug().get(Slugs.slugify(value));
        return city != null ? city : snapshot.citiesByName().get(value.trim().toLowerCase(Locale.ROOT));
    }

    private static List<String> prefixes(java.sql.Array array) throws java.sql.SQLException {
        if (array == null) {
            return List.of();
        }
        try {
            return List.of((String[]) array.getArray());
        } finally {
            array.free();
        }
    }

    private Snapshot load() {
        Snapshot loaded = readSnapshot.execute(status -> {
            long version = jdbc.queryForObject("SELECT version FROM place_reference WHERE id = 1", Long.class);
            List<City> cities = jdbc.query("""
                    SELECT id, slug, name, state, latitude, longitude, active, pincode_prefixes FROM cities
                    """, (rs, i) -> new City(rs.getObject("id", UUID.class), rs.getString("slug"),
                    rs.getString("name"), rs.getString("state"), rs.getObject("latitude", Double.class),
                    rs.getObject("longitude", Double.class), rs.getBoolean("active"),
                    prefixes(rs.getArray("pincode_prefixes"))));
            List<Locality> localities = jdbc.query("""
                    SELECT l.id, l.slug, l.url_slug, l.name, l.latitude, l.longitude,
                           c.id AS city_id, c.slug AS city_slug, c.name AS city_name, c.state AS city_state
                    FROM localities l
                    JOIN cities c ON c.id = l.city_id
                    """, (rs, i) -> new Locality(rs.getObject("id", UUID.class), rs.getString("slug"),
                    rs.getString("url_slug"), rs.getString("name"), rs.getObject("city_id", UUID.class),
                    rs.getString("city_slug"), rs.getString("city_name"), rs.getString("city_state"),
                    rs.getObject("latitude", Double.class), rs.getObject("longitude", Double.class)));
            List<Redirect> redirects = jdbc.query("""
                    SELECT kind, old_city_slug, old_slug, target_id FROM place_slug_redirects ORDER BY id
                    """, (rs, i) -> new Redirect(rs.getString("kind"), rs.getString("old_city_slug"),
                    rs.getString("old_slug"), rs.getObject("target_id", UUID.class)));
            return Snapshot.of(version, cities, localities, redirects);
        });
        log.info("Places registry loaded: version {}, {} cities, {} localities, {} aliases", loaded.version(),
                loaded.cities().size(), loaded.localities().size(), loaded.aliases().size());
        return loaded;
    }
}
