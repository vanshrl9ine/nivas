package com.nivas.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * the longest ending that names a place wins.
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

    /** After one of these comes a place, so a short typo is worth forgiving. */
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
        List<Match> matches = match(entries, text, MIN_TYPO, counts);
        while (matches.isEmpty() && text.indexOf('-') > 0) {
            String dropped = text.substring(0, text.indexOf('-'));
            text = text.substring(text.indexOf('-') + 1);
            if (text.length() >= MIN_ENDING) {
                matches = match(entries, text,
                        BEFORE_A_PLACE.contains(dropped) ? MIN_TYPO : MIN_ENDING_TYPO, counts);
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

    private static List<Match> match(List<Entry> entries, String text, int minTypo, PlaceCounts counts) {
        List<Match> matches = new ArrayList<>();
        for (Entry entry : entries) {
            Stream.concat(
                    entry.keys().stream().map(key -> rank(key, text, text.length() >= minTypo)),
                    Stream.of(rankBeforeCity(entry, text)))
                    .filter(Objects::nonNull)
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

    /** How the text before the locality's city, whole or half typed, matches the locality; null when it does not. */
    private static Rank rankBeforeCity(Entry entry, String text) {
        Rank best = null;
        // From MIN_ENDING, so that the "in" of "in bengaluru" is not the start of Indiranagar.
        for (int dash = text.indexOf('-', MIN_ENDING); dash > 0 && best == null; dash = text.indexOf('-', dash + 1)) {
            String city = text.substring(dash + 1);
            if (entry.cityKeys().stream().anyMatch(key -> key.startsWith(city))) {
                String name = text.substring(0, dash);
                best = rank(entry.keys().getFirst(), name, name.length() >= MIN_ENDING_TYPO);
            }
        }
        return best;
    }

    /** How {@code text} matches the start of {@code key} or of a word in it; null when it does not. */
    private static Rank rank(String key, String text, boolean allowTypo) {
        if (key.equals(text)) {
            return Rank.EXACT;
        }
        if (key.startsWith(text)) {
            return Rank.PREFIX;
        }
        if (key.contains("-" + text)) {
            return Rank.WORD_START;
        }
        if (!allowTypo) {
            return null;
        }
        String rest = key;
        while (!startsWithOneTypo(rest, text)) {
            if (rest.indexOf('-') < 0) {
                return null;
            }
            rest = rest.substring(rest.indexOf('-') + 1);
        }
        return Rank.TYPO;
    }

    /** Whether one wrong, missing, extra or swapped letter turns {@code text} into a prefix of {@code name}. */
    private static boolean startsWithOneTypo(String name, String text) {
        int i = 0;
        while (i < name.length() && i < text.length() && name.charAt(i) == text.charAt(i)) {
            i++;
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
