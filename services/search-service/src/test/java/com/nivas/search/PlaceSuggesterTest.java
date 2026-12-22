package com.nivas.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.query.Query;
import org.springframework.data.elasticsearch.core.suggest.response.CompletionSuggestion;
import org.springframework.data.elasticsearch.core.suggest.response.Suggest;

import com.nivas.places.PlacesClient;
import com.nivas.places.PlacesClient.Alias;
import com.nivas.places.PlacesClient.City;
import com.nivas.places.PlacesClient.Directory;
import com.nivas.places.PlacesClient.Locality;
import com.nivas.search.SuggestCityScope.PlaceCounts;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.SuggestionResponse;
import com.nivas.search.dto.SearchDtos.SuggestionResponse.Place;
import com.nivas.search.dto.SearchDtos.SuggestionResponse.PlaceType;

class PlaceSuggesterTest {

    private static final PlaceCounts COUNTS = new PlaceCounts(
            Map.of("bengaluru", 40L, "mumbai", 30L, "pune", 20L),
            Map.of("bengaluru-koramangala", 12L, "bengaluru-hsr-layout", 5L, "mumbai-bandra-west", 9L,
                    "mumbai-andheri-west", 15L, "pune-koregaon-park", 25L));

    /** No service clients: any network call from a keystroke is a NullPointerException here. */
    private final PlacesClient places = new PlacesClient(null, Clock.systemUTC(), Duration.ZERO);
    private final PlaceSuggester suggester = new PlaceSuggester(places);

    @BeforeEach
    void directory() {
        places.replace(new Directory(1,
                List.of(new City("bengaluru", "Bengaluru", "Karnataka", true),
                        new City("mumbai", "Mumbai", "Maharashtra", true),
                        new City("navi-mumbai", "Navi Mumbai", "Maharashtra", true),
                        new City("pune", "Pune", "Maharashtra", true),
                        new City("delhi", "Delhi", "Delhi", true),
                        new City("noida", "Noida", "Uttar Pradesh", true),
                        new City("shimla", "Shimla", "Himachal Pradesh", false)),
                List.of(locality("bengaluru", "koramangala", "Koramangala"),
                        locality("bengaluru", "hsr-layout", "HSR Layout"),
                        locality("bengaluru", "indiranagar", "Indiranagar"),
                        locality("mumbai", "bandra-west", "Bandra West"),
                        locality("mumbai", "andheri", "Andheri"),
                        locality("mumbai", "andheri-west", "Andheri West"),
                        locality("pune", "koregaon-park", "Koregaon Park"),
                        locality("pune", "cafe-road", "Café Road"),
                        locality("delhi", "saket", "Saket"),
                        locality("noida", "sector-62", "Sector 62"),
                        locality("mumbai", "malad-west", "Malad West"),
                        locality("mumbai", "lower-parel", "Lower Parel"),
                        locality("pune", "baner", "Baner"),
                        locality("shimla", "mall-road", "Mall Road"),
                        locality("gone", "lost-road", "Lost Road")),
                List.of(new Alias("bangalore", "bengaluru"), new Alias("blr", "bengaluru"),
                        new Alias("bombay", "mumbai"), new Alias("new-delhi", "delhi"), new Alias("simla", "shimla"))));
    }

    @ParameterizedTest(name = "[{0}] offers {1} first")
    @CsvSource({
            "kora, Koramangala",
            "KORAMANGALA, Koramangala",
            "layout, HSR Layout",
            "hsr lay, HSR Layout",
            "café, Café Road",
            "CAFE r, Café Road",
            "bangalore, Bengaluru",
            "blr, Bengaluru",
            "bomb, Mumbai",
            "navi mum, Navi Mumbai",
    })
    void matchesStartsOfNamesWordsAndAliases(String typed, String first) {
        assertThat(names(typed, null)).startsWith(first);
    }

    @ParameterizedTest(name = "[{0}] offers {1}")
    @DisplayName("one wrong, missing, extra or swapped letter is forgiven")
    @CsvSource({
            "kotamangala, Koramangala",
            "kormangala, Koramangala",
            "korramangala, Koramangala",
            "koramnagala, Koramangala",
            "jndira, Indiranagar",
            "layuot, HSR Layout",
            "hsrlayout, HSR Layout",
            "bangalroe, Bengaluru",
            "punee, Pune",
    })
    void forgivesOneTypo(String typed, String expected) {
        assertThat(names(typed, null)).containsExactly(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = { "ptn", "kprzmangala", "ora", "mangala", "atlantis", "!!!", "कोरमंगला" })
    void offersNothingForTwoTyposShortTyposOrTheMiddleOfAWord(String typed) {
        assertThat(names(typed, null)).isEmpty();
    }

    @Test
    void exactThenPrefixThenWordStartThenTypo() {
        // Andheri West has more homes than Andheri, and Koregaon Park than Koramangala.
        assertThat(names("andheri", null)).containsExactly("Andheri", "Andheri West");
        assertThat(names("kora", null)).containsExactly("Koramangala", "Koregaon Park");
        assertThat(names("mumbai", null)).containsExactly("Mumbai", "Navi Mumbai");
    }

    @Test
    void moreLiveHomesFirstThenName() {
        assertThat(names("kor", null)).containsExactly("Koregaon Park", "Koramangala");
        assertThat(names("west", null)).containsExactly("Andheri West", "Bandra West", "Malad West");
        assertThat(suggester.suggest("kor", null, null)).extracting(Place::name)
                .containsExactly("Koramangala", "Koregaon Park");
    }

    @Test
    void theCityBeingSearchedComesFirstAndOthersFillTheRoomLeft() {
        assertThat(names("kor", "bengaluru")).containsExactly("Koramangala", "Koregaon Park");
        assertThat(names("bandra", "bengaluru")).containsExactly("Bandra West");

        List<Locality> sectors = new java.util.ArrayList<>();
        for (int i = 1; i <= 7; i++) {
            sectors.add(locality("mumbai", "sector-" + i, "Sector " + i));
        }
        sectors.add(locality("pune", "sector-9", "Sector 9"));
        places.replace(new Directory(2, List.of(new City("mumbai", "Mumbai", "Maharashtra", true),
                new City("pune", "Pune", "Maharashtra", true)), sectors));
        assertThat(names("sector", "pune"))
                .containsExactly("Sector 9", "Sector 1", "Sector 2", "Sector 3", "Sector 4", "Sector 5");
    }

    @ParameterizedTest(name = "[{0}] offers {1}")
    @DisplayName("the longest ending that names a place counts when the whole text does not")
    @CsvSource({
            "2 bhk in kora, Koramangala",
            "2 bhk koramangala, Koramangala",
            "3 BHK flat in Hsr Layout, HSR Layout",
            "villa near bandra w, Bandra West",
            "2 bhk in kormangala, Koramangala",
            "house in blr, Bengaluru",
    })
    void theEndingOfALongerQuery(String typed, String first) {
        assertThat(names(typed, null)).startsWith(first);
    }

    @ParameterizedTest(name = "[{0}] offers only {1}")
    @DisplayName("a locality followed by its city, whole or half typed, stays the locality")
    @CsvSource(delimiter = '|', value = {
            "koramangala, bengaluru | Koramangala",
            "Koramangala Bangalore | Koramangala",
            "koramangala b | Koramangala",
            "koramangala ban | Koramangala",
            "koramangla bangalore | Koramangala",
            "hsr bangalore | HSR Layout",
            "saket delhi | Saket",
            "saket new del | Saket",
            "koramangala banglore | Koramangala",
            "saket dehli | Saket",
            "sakt delhi | Saket",
            "sector 62, noida | Sector 62",
            "sectr 62 noida | Sector 62",
            "sector noida | Sector 62",
            "andheri west mumbai | Andheri West",
            "2 bhk in koramangala bengaluru | Koramangala",
    })
    void aLocalityFollowedByItsCity(String typed, String expected) {
        assertThat(names(typed, null)).containsExactly(expected);
    }

    @ParameterizedTest(name = "[{0}] offers only {1}")
    @DisplayName("other words before a city leave the city")
    @CsvSource({
            "2 bhk in bengaluru, Bengaluru",
            "flats bengaluru, Bengaluru",
            "flat for sale delhi, Delhi",
            "saket pune, Pune",
            "btm layout bangalore, Bengaluru",
            "kalyani park pune, Pune",
            "sector 63 noida, Noida",
            "sector 6 noida, Noida",
            "sector 162 noida, Noida",
            "new delhi, Delhi",
    })
    void otherWordsBeforeACity(String typed, String expected) {
        assertThat(names(typed, null)).containsExactly(expected);
    }

    @Test
    void theLastWordOfAnUnknownLocalityIsNotAnotherOne() {
        assertThat(names("borivali west mumbai", null)).containsExactly("Mumbai");
        assertThat(names("btm layout", null)).isEmpty();
        assertThat(names("2 bhk near park", null)).isEmpty();
    }

    @Test
    void anotherNumberIsNotATypo() {
        assertThat(names("sector 6", null)).containsExactly("Sector 62");
        assertThat(names("sectro 62", null)).containsExactly("Sector 62");
        assertThat(names("sector 63", null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "2 bhk near bank", "2 bhk near mall", "2 bhk near lake",
            "flat at sale", "2 bhk in land", "2 bhk in best", "near tower" })
    void aLandmarkIsNotATypoOfAPlace(String typed) {
        assertThat(names(typed, null)).isEmpty();
    }

    @Test
    void aShortTypoIsForgivenOnlyWhereAPlaceIsExpected() {
        assertThat(names("2 bhk in sakt", null)).containsExactly("Saket");
        assertThat(names("2 bhk near punr", null)).containsExactly("Pune");
        assertThat(names("2 bhk sakt", null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "2 bhk", "2 bhk in", "2 bhk for sale", "2 bhk in k", "koramangala atlantis" })
    void anEndingThatNamesNoPlaceOffersNothing(String typed) {
        assertThat(names(typed, null)).isEmpty();
    }

    @Test
    void onlyActiveCitiesAndTheirLocalities() {
        assertThat(names("shimla", null)).isEmpty();
        assertThat(names("simla", null)).isEmpty();
        assertThat(names("mall road", null)).isEmpty();
        assertThat(names("lost", null)).isEmpty();
    }

    @Test
    void placesCarryTheirKeysAndCounts() {
        assertThat(suggester.suggest("koram", null, COUNTS)).containsExactly(new Place(PlaceType.LOCALITY,
                "Koramangala", "Bengaluru", "bengaluru", "bengaluru-koramangala", "koramangala", 12L));
        assertThat(suggester.suggest("beng", null, COUNTS)).containsExactly(
                new Place(PlaceType.CITY, "Bengaluru", "Bengaluru", "bengaluru", null, null, 40L));
        assertThat(suggester.suggest("indira", null, COUNTS)).extracting(Place::listings).containsExactly(0L);
        assertThat(suggester.suggest("indira", null, null)).extracting(Place::listings).containsOnlyNulls();
    }

    @Test
    void aReloadedDirectoryIsUsedAndAMissingOneOffersNothing() {
        assertThat(names("whitefield", null)).isEmpty();
        places.replace(new Directory(2, List.of(new City("bengaluru", "Bengaluru", "Karnataka", true)),
                List.of(locality("bengaluru", "whitefield", "Whitefield"))));
        assertThat(names("whitefield", null)).containsExactly("Whitefield");

        PlacesClient unloaded = new PlacesClient(null, Clock.systemUTC(), Duration.ZERO);
        assertThat(new PlaceSuggester(unloaded).suggest("kora", null, COUNTS)).isEmpty();
    }

    @Test
    void placesStillAnswerWithoutCountsWhenElasticsearchFails() {
        ElasticsearchOperations down = mock(ElasticsearchOperations.class);
        when(down.search(any(Query.class), eq(PropertyDocument.class))).thenThrow(new IllegalStateException("down"));
        SuggestCityScope scope = mock(SuggestCityScope.class);
        // No city given, so the lookup first needs the city scope, which is an aggregation too.
        when(scope.lowercasedCityNames()).thenThrow(new IllegalStateException("down"));
        PropertyDiscoveryService service = new PropertyDiscoveryService(down, null, scope, places, suggester);

        for (String city : new String[] { null, "bengaluru", "atlantis" }) {
            SuggestionResponse response = service.suggest("koram", city);
            assertThat(response.suggestions()).isEmpty();
            assertThat(response.places()).singleElement().satisfies(place -> {
                assertThat(place.localitySlug()).isEqualTo("bengaluru-koramangala");
                assertThat(place.listings()).isNull();
            });
        }
    }

    @Test
    void aFailedCountKeepsTheSuggestions() {
        ElasticsearchOperations up = mock(ElasticsearchOperations.class);
        var option = new CompletionSuggestion.Entry.Option<PropertyDocument>("Koramangala 2 BHK", null, 1.0, false,
                Map.of(), null, null, null);
        var completions = new CompletionSuggestion<>("listing-suggest", 8,
                List.of(new CompletionSuggestion.Entry<>("koram", 0, 5, List.of(option))));
        SearchHits<PropertyDocument> hits = mock();
        when(hits.getSuggest()).thenReturn(new Suggest(List.of(completions), false));
        when(up.search(any(Query.class), eq(PropertyDocument.class))).thenReturn(hits);
        SuggestCityScope scope = mock(SuggestCityScope.class);
        when(scope.placeCounts()).thenThrow(new IllegalStateException("down"));

        SuggestionResponse response = new PropertyDiscoveryService(up, null, scope, places, suggester)
                .suggest("koram", "bengaluru");

        assertThat(response.suggestions()).extracting(SuggestionResponse.Suggestion::text)
                .containsExactly("Koramangala 2 BHK");
        assertThat(response.places()).singleElement().extracting(Place::listings).isNull();
    }

    private List<String> names(String typed, String citySlug) {
        return suggester.suggest(typed, citySlug, COUNTS).stream().map(Place::name).toList();
    }

    private static Locality locality(String citySlug, String urlSlug, String name) {
        return new Locality(citySlug + "-" + urlSlug, urlSlug, name, citySlug, null, null);
    }
}
