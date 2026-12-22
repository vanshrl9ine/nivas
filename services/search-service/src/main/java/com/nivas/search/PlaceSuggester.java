package com.nivas.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.nivas.common.Slugs;
import com.nivas.places.PlacesClient;
import com.nivas.places.PlacesClient.City;
import com.nivas.places.PlacesClient.Directory;
import com.nivas.search.SuggestCityScope.PlaceCounts;
import com.nivas.search.dto.SearchDtos.SuggestionResponse.Place;
import com.nivas.search.dto.SearchDtos.SuggestionResponse.PlaceType;

/**
 * The cities and localities a partly typed query names, from the places
 * directory in memory.
 *
 * <p>Names, aliases and the typed text are compared as slugs, which is what
 * makes the match blind to case, accents and punctuation.
 *
 * <p>People type "2 bhk in kora", not "kora". When the whole text names no
 * place, leading words are dropped one at a time until what is left does, so
 * the longest ending that names a place wins. Such an ending must be the start
 * of a name: the directory does not know every locality, and "layout", left of
 * "btm layout", is not HSR Layout.
 *
 * <p>A locality may be followed by its city, whole or half typed: "sector 62,
 * noida", "koramangala ban".
 */
@Component
class PlaceSuggester {

    static final int MAX_PLACES = 6;

    /** Shorter text is one edit away from half the directory. */
    private static final int MIN_TYPO = 4;

    /** An ending shorter than this is a word like "in", not the start of a place. */
    private static final int MIN_ENDING = 3;

    /** Higher than {@link #MIN_TYPO}: in "2 bhk for sale", "sale" is one edit from Saket. */
    private static final int MIN_ENDING_TYPO = 6;

    /** Shorter city names are too close to other words, as "noda" is to "node". */
    private static final int MIN_CITY_TYPO = 5;

    /**
     * After one of these comes a place, so a typo from {@link #MIN_TYPO} letters
     * is forgiven when it is in a whole name: "sakt" is Saket, but "mall" is not
     * the start of Malad.
     */
    private static final Set<String> BEFORE_A_PLACE = Set.of("in", "near", "at", "around");

    /** Best first. */
    private enum Rank {
        EXACT, PREFIX, WORD_START, TYPO
    }

    private record Entry(PlaceType type, String name, City city, String localitySlug, String localityUrlSlug,
            List<String> keys, List<String> cityKeys) {
    }

    private record Match(Rank rank, Place place) {
    }

    private record Index(Directory directory, List<Entry> entries) {
    }

    private final PlacesClient places;
    private volatile Index index;

    PlaceSuggester(PlacesClient places) {
        this.places = places;
    }

    /**
     * @param citySlug canonical slug of the city being searched, whose places come first; null for none
     * @param counts   null when unknown
     */
    List<Place> suggest(String typed, String citySlug, PlaceCounts counts) {
        String text = Slugs.slugify(typed);
        if (text.isEmpty()) {
            return List.of();
        }
        List<Entry> entries = entries();
        List<Match> matches = match(entries, text, PlaceSuggester::rank, counts);
        while (matches.isEmpty() && text.indexOf('-') > 0) {
            String dropped = text.substring(0, text.indexOf('-'));
            text = text.substring(text.indexOf('-') + 1);
            if (text.length() >= MIN_ENDING) {
                boolean placeFollows = BEFORE_A_PLACE.contains(dropped);
                matches = match(entries, text,
                        (key, ending) -> rankFromStart(key, ending, MIN_ENDING_TYPO, placeFollows), counts);
            }
        }
        return matches.stream()
                .sorted(Comparator.comparing((Match m) -> !m.place().citySlug().equals(citySlug))
                        .thenComparing(Match::rank)
                        .thenComparing(m -> m.place().listings() == null ? 0L : -m.place().listings())
                        .thenComparing(m -> m.place().name())
                        .thenComparing(m -> m.place().city()))
                .limit(MAX_PLACES)
                .map(Match::place)
                .toList();
    }

    private static List<Match> match(List<Entry> entries, String text, BiFunction<String, String, Rank> ranking,
            PlaceCounts counts) {
        List<Match> matches = new ArrayList<>();
        Map<City, List<String>> beforeCity = new HashMap<>();
        for (Entry entry : entries) {
            Stream<Rank> ranks = entry.keys().stream().map(key -> ranking.apply(key, text));
            if (entry.type() == PlaceType.LOCALITY) {
                ranks = Stream.concat(ranks, beforeCity
                        .computeIfAbsent(entry.city(), city -> beforeCity(text, entry.cityKeys())).stream()
                        .map(name -> rankFinished(entry.keys().getFirst(), name)));
            }
            ranks.filter(Objects::nonNull)
                    .min(Comparator.naturalOrder())
                    .ifPresent(rank -> matches.add(new Match(rank, toPlace(entry, counts))));
        }
        return matches;
    }

    private static Place toPlace(Entry entry, PlaceCounts counts) {
        Long listings = null;
        if (counts != null) {
            listings = entry.type() == PlaceType.CITY
                    ? counts.cities().getOrDefault(entry.city().slug(), 0L)
                    : counts.localities().getOrDefault(entry.localitySlug(), 0L);
        }
        return new Place(entry.type(), entry.name(), entry.city().name(), entry.city().slug(),
                entry.localitySlug(), entry.localityUrlSlug(), listings);
    }

    /** What is left of {@code text} before each ending that is this city, whole or half typed. */
    private static List<String> beforeCity(String text, List<String> cityKeys) {
        List<String> names = new ArrayList<>();
        // From MIN_ENDING, so that the "in" of "in bengaluru" is not the start of Indiranagar.
        for (int dash = text.indexOf('-', MIN_ENDING); dash > 0; dash = text.indexOf('-', dash + 1)) {
            String city = text.substring(dash + 1);
            if (cityKeys.stream().anyMatch(key -> key.startsWith(city)
                    || city.length() >= MIN_CITY_TYPO && startsWithOneTypo(key, city))) {
                names.add(text.substring(0, dash));
            }
        }
        return names;
    }

    /** How {@code name}, finished because its city is typed after it, matches the start of {@code key}. */
    private static Rank rankFinished(String key, String name) {
        // "sector 6" is not Sector 62 any more.
        boolean numberGoesOn = key.startsWith(name) && key.length() > name.length()
                && Character.isDigit(key.charAt(name.length()));
        return numberGoesOn ? null : rankFromStart(key, name, MIN_ENDING_TYPO, true);
    }

    /** How {@code text} matches the start of {@code key} or of a word in it; null when it does not. */
    private static Rank rank(String key, String text) {
        Rank best = rankFromStart(key, text, MIN_TYPO, false);
        if (best == Rank.EXACT || best == Rank.PREFIX) {
            return best;
        }
        for (int dash = key.indexOf('-'); dash > 0; dash = key.indexOf('-', dash + 1)) {
            Rank word = rankFromStart(key.substring(dash + 1), text, MIN_TYPO, false);
            if (word == Rank.EXACT || word == Rank.PREFIX) {
                return Rank.WORD_START;
            }
            best = best == null ? word : best;
        }
        return best;
    }

    /**
     * @param minTypo       length from which one typo is forgiven
     * @param wholeNameTypo whether one is forgiven from {@link #MIN_TYPO} already when the rest is the whole name
     */
    private static Rank rankFromStart(String key, String text, int minTypo, boolean wholeNameTypo) {
        if (key.equals(text)) {
            return Rank.EXACT;
        }
        if (key.startsWith(text)) {
            return Rank.PREFIX;
        }
        boolean typo = text.length() >= minTypo && startsWithOneTypo(key, text)
                || wholeNameTypo && text.length() >= MIN_TYPO && isOneTypoFrom(key, text);
        return typo && sameNumbers(key, text) ? Rank.TYPO : null;
    }

    /** Sector 63 is not a typo of Sector 62. */
    private static boolean sameNumbers(String key, String text) {
        String typed = text.replaceAll("\\D+", " ").trim();
        return typed.isEmpty() || typed.equals(key.replaceAll("\\D+", " ").trim());
    }

    /** Whether one typo is all that separates the two, rather than {@code text} from a start of {@code name}. */
    private static boolean isOneTypoFrom(String name, String text) {
        return startsWithOneTypo(name, text) && startsWithOneTypo(text, name);
    }

    /** Whether one wrong, missing, extra or swapped letter turns {@code text} into a prefix of {@code name}. */
    private static boolean startsWithOneTypo(String name, String text) {
        int i = 0;
        while (i < name.length() && i < text.length() && name.charAt(i) == text.charAt(i)) {
            i++;
        }
        if (i == text.length()) {
            return true;
        }
        if (i == name.length()) {
            return text.length() == i + 1;
        }
        String rest = text.substring(i + 1);
        boolean wrong = name.startsWith(rest, i + 1);
        boolean missing = name.startsWith(text.substring(i), i + 1);
        boolean extra = name.startsWith(rest, i);
        boolean swapped = !rest.isEmpty() && i + 1 < name.length()
                && text.charAt(i) == name.charAt(i + 1) && rest.charAt(0) == name.charAt(i)
                && name.startsWith(rest.substring(1), i + 2);
        return wrong || missing || extra || swapped;
    }

    /** The directory's active cities and their localities, slugified once per loaded copy. */
    private List<Entry> entries() {
        Directory directory = places.cached().orElse(null);
        if (directory == null) {
            return List.of();
        }
        Index current = index;
        if (current == null || current.directory() != directory) {
            current = new Index(directory, build(directory));
            index = current;
        }
        return current.entries();
    }

    private static List<Entry> build(Directory directory) {
        List<Entry> entries = new ArrayList<>();
        Map<String, City> cities = new HashMap<>();
        Map<String, List<String>> cityKeys = new HashMap<>();
        for (City city : directory.cities()) {
            if (city.active()) {
                cities.put(city.slug(), city);
                List<String> keys = new ArrayList<>(List.of(Slugs.slugify(city.name())));
                directory.aliases().stream()
                        .filter(alias -> city.slug().equals(alias.citySlug()))
                        .forEach(alias -> keys.add(Slugs.slugify(alias.alias())));
                entries.add(new Entry(PlaceType.CITY, city.name(), city, null, null, keys, List.of()));
                cityKeys.put(city.slug(), keys);
            }
        }
        for (PlacesClient.Locality locality : directory.localities()) {
            City city = cities.get(locality.citySlug());
            if (city != null) {
                entries.add(new Entry(PlaceType.LOCALITY, locality.name(), city, locality.slug(),
                        locality.urlSlug(), List.of(Slugs.slugify(locality.name())), cityKeys.get(city.slug())));
            }
        }
        return entries;
    }
}
