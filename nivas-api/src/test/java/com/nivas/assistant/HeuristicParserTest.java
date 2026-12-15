package com.nivas.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.nivas.catalog.LocalityRepository;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.ListingType;
import com.nivas.catalog.domain.Locality;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.search.dto.SearchDtos.SearchRequest;

/**
 * The parser, without a database or a cluster.
 *
 * <p>Worth testing hard because the failure mode is quiet: a budget read a
 * hundred times too small returns an empty result set, which looks exactly like
 * "nothing matched" rather than like a bug.
 */
class HeuristicParserTest {

    private HeuristicParser parser;

    @BeforeEach
    void setUp() {
        /*
         * Built before the stubbing below, not inside it. Nesting when() inside
         * a when() argument is an UnfinishedStubbingException — Mockito records
         * stubbing globally, so the inner calls land inside the outer one.
         */
        List<Locality> known = List.of(
                locality("Koramangala", "bengaluru-koramangala", "Bengaluru"),
                locality("Indiranagar", "bengaluru-indiranagar", "Bengaluru"),
                locality("Bandra West", "mumbai-bandra-west", "Mumbai"));

        LocalityRepository localities = mock(LocalityRepository.class);
        when(localities.findAll()).thenReturn(known);
        when(localities.findDistinctCities()).thenReturn(List.of("Bengaluru", "Mumbai", "Pune"));
        parser = new HeuristicParser(localities);
    }

    @Nested
    @DisplayName("money")
    class Money {

        @Test
        @DisplayName("reads the units people actually speak")
        void indianUnits() {
            assertThat(HeuristicParser.parseMoney("40k")).isEqualByComparingTo("40000");
            assertThat(HeuristicParser.parseMoney("40 k")).isEqualByComparingTo("40000");
            assertThat(HeuristicParser.parseMoney("50 lakh")).isEqualByComparingTo("5000000");
            assertThat(HeuristicParser.parseMoney("50lakhs")).isEqualByComparingTo("5000000");
            assertThat(HeuristicParser.parseMoney("1.2 cr")).isEqualByComparingTo("12000000");
            assertThat(HeuristicParser.parseMoney("1.2crore")).isEqualByComparingTo("12000000");
            assertThat(HeuristicParser.parseMoney("₹35000")).isEqualByComparingTo("35000");
            assertThat(HeuristicParser.parseMoney("35000")).isEqualByComparingTo("35000");
        }

        @Test
        @DisplayName("a bare number is taken at face value, not guessed at")
        void bareNumbersAreNotScaled() {
            // Tempting to infer "40" means 40k because nobody rents for ₹40.
            // Guessing here would silently rewrite a user's budget, and being
            // wrong is worse than returning nothing.
            assertThat(HeuristicParser.parseMoney("40")).isEqualByComparingTo("40");
        }

        @Test
        @DisplayName("nonsense yields null rather than zero")
        void unparseable() {
            assertThat(HeuristicParser.parseMoney("cheap")).isNull();
            assertThat(HeuristicParser.parseMoney(null)).isNull();
        }
    }

    @Nested
    @DisplayName("extraction")
    class Extraction {

        @Test
        @DisplayName("a full sentence becomes filters")
        void fullSentence() {
            QueryIntent intent = parser.parse(
                    "2bhk for rent in koramangala under 40k with parking, pet friendly, not ground floor",
                    null);
            SearchRequest req = intent.request();

            assertThat(req.listingType()).isEqualTo(ListingType.RENT);
            assertThat(req.bedrooms()).containsExactly((short) 2);
            assertThat(req.maxPrice()).isEqualByComparingTo("40000");
            assertThat(req.localitySlugs()).containsExactly("bengaluru-koramangala");
            assertThat(req.amenities()).contains(Amenity.PARKING, Amenity.PET_FRIENDLY);
            assertThat(req.notGroundFloor()).isTrue();

            // A locality implies its city without the user naming it.
            assertThat(req.city()).isEqualTo("Bengaluru");
        }

        @Test
        @DisplayName("a range is read as a range")
        void betweenRange() {
            SearchRequest req = parser.parse("flats between 30k and 60k in mumbai", null).request();

            assertThat(req.minPrice()).isEqualByComparingTo("30000");
            assertThat(req.maxPrice()).isEqualByComparingTo("60000");
            assertThat(req.city()).isEqualTo("Mumbai");
        }

        @Test
        @DisplayName("the longer amenity phrase wins")
        void longestPhraseWins() {
            SearchRequest req = parser.parse("villa with swimming pool", null).request();

            // "pool" is a substring of "swimming pool"; matching short-first
            // would produce the right answer here by luck and the wrong one for
            // any pair where the shorter phrase maps elsewhere.
            assertThat(req.amenities()).containsExactly(Amenity.SWIMMING_POOL);
        }

        @Test
        @DisplayName("Indian rental vocabulary is understood")
        void domainVocabulary() {
            SearchRequest req = parser.parse(
                    "ready to move semi furnished flat for bachelors, rera approved", null).request();

            assertThat(req.possessionStatuses()).containsExactly(PossessionStatus.READY_TO_MOVE);
            assertThat(req.tenantPreference()).isEqualTo(TenantPreference.BACHELORS);
            assertThat(req.reraApprovedOnly()).isTrue();
        }

        @Test
        @DisplayName("what it cannot parse is reported, not silently dropped")
        void unmatchedIsReported() {
            QueryIntent intent = parser.parse("2bhk in koramangala close to a good school", null);

            // The phrase still reaches Elasticsearch as free text, so it ranks;
            // it just does not filter. A user told nothing would assume it did.
            assertThat(intent.unmatched()).isNotEmpty();
            assertThat(intent.request().q()).contains("school");
        }

        @Test
        @DisplayName("a vague message asks a question instead of pretending")
        void vagueMessage() {
            QueryIntent intent = parser.parse("somewhere nice please", null);

            assertThat(intent.isVague()).isTrue();
            assertThat(intent.followUp()).isNotNull();
        }
    }

    @Nested
    @DisplayName("refinement")
    class Refinement {

        @Test
        @DisplayName("a follow-up narrows the previous search rather than replacing it")
        void followUpKeepsContext() {
            SearchRequest first = parser.parse("2bhk for rent in koramangala under 40k", null).request();

            SearchRequest second = parser.parse("actually make it 3 bedrooms", first).request();

            assertThat(second.bedrooms()).containsExactly((short) 3);
            // Everything the user already said has to survive, or the
            // conversation is just a series of unrelated searches.
            assertThat(second.localitySlugs()).containsExactly("bengaluru-koramangala");
            assertThat(second.maxPrice()).isEqualByComparingTo("40000");
            assertThat(second.listingType()).isEqualTo(ListingType.RENT);
        }

        @Test
        @DisplayName("raising the budget replaces the old ceiling")
        void budgetIsOverwritten() {
            SearchRequest first = parser.parse("2bhk under 40k in mumbai", null).request();
            SearchRequest second = parser.parse("make it under 60k", first).request();

            assertThat(second.maxPrice()).isEqualByComparingTo("60000");
            assertThat(second.bedrooms()).containsExactly((short) 2);
        }
    }

    private static Locality locality(String name, String slug, String city) {
        Locality locality = mock(Locality.class);
        when(locality.getName()).thenReturn(name);
        when(locality.getSlug()).thenReturn(slug);
        when(locality.getCity()).thenReturn(city);
        return locality;
    }

    @SuppressWarnings("unused")
    private static BigDecimal rupees(String value) {
        return new BigDecimal(value);
    }
}
