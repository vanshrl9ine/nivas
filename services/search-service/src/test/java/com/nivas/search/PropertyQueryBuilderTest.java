package com.nivas.search;

import static com.nivas.search.SearchRequestBuilder.request;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.StringWriter;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.search.dto.SearchDtos.SortOption;

import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.json.JsonpSerializable;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import jakarta.json.stream.JsonGenerator;

/**
 * Verifies the generated Elasticsearch query by serialising it to JSON.
 *
 * <p>No cluster is needed, which is the point: query construction is where search
 * bugs actually live, and asserting on the emitted DSL catches them in
 * milliseconds rather than behind a container boot. It also pins the decisions
 * that are easy to undo by accident — filters staying out of the scoring clause,
 * amenities being AND rather than OR, the status guard always being present.
 */
class PropertyQueryBuilderTest {

    private static final JsonpMapper JSONP = new JacksonJsonpMapper();
    private static final ObjectMapper JACKSON = new ObjectMapper();

    private PropertyQueryBuilder builder;

    @BeforeEach
    void setUp() {
        builder = new PropertyQueryBuilder();
    }

    private static JsonNode toJson(JsonpSerializable serializable) {
        StringWriter writer = new StringWriter();
        try (JsonGenerator generator = JSONP.jsonProvider().createGenerator(writer)) {
            serializable.serialize(generator, JSONP);
        }
        try {
            return JACKSON.readTree(writer.toString());
        } catch (Exception ex) {
            throw new AssertionError("Query did not serialise to valid JSON: " + writer, ex);
        }
    }

    /** Unwraps the function_score wrapper that text queries are nested inside. */
    private static JsonNode boolNode(JsonNode query) {
        return query.has("function_score")
                ? query.path("function_score").path("query").path("bool")
                : query.path("bool");
    }

    private JsonNode filtersOf(SearchRequest request) {
        return boolNode(toJson(builder.build(request))).path("filter");
    }

    @Nested
    @DisplayName("structure")
    class Structure {

        @Test
        @DisplayName("every query filters to ACTIVE listings")
        void alwaysFiltersToActive() {
            JsonNode filters = filtersOf(request().build());

            assertThat(filters).isNotEmpty();
            assertThat(filters.toString()).contains("\"status\"").contains("ACTIVE");
        }

        @Test
        @DisplayName("with no text the query is a plain bool, not a function_score")
        void noBoostsWithoutText() {
            JsonNode json = toJson(builder.build(request().build()));

            assertThat(json.has("function_score"))
                    .as("scoring functions are pointless when every document ties")
                    .isFalse();
            assertThat(json.has("bool")).isTrue();
        }

        @Test
        @DisplayName("free text produces a multi_match inside must, wrapped in boosts")
        void textProducesMultiMatch() {
            JsonNode json = toJson(builder.build(request().q("2 bhk koramangala").build()));

            assertThat(json.has("function_score")).isTrue();

            String must = boolNode(json).path("must").toString();
            assertThat(must).contains("multi_match").contains("title^4");
        }

        @Test
        @DisplayName("structured constraints go in filter, never in must")
        void structuredConstraintsStayUnscored() {
            SearchRequest req = request()
                    .q("koramangala")
                    .city("Bengaluru")
                    .listingType(ListingType.RENT)
                    .propertyTypes(PropertyType.APARTMENT)
                    .price("20000", "50000")
                    .build();

            JsonNode bool = boolNode(toJson(builder.build(req)));

            assertThat(bool.path("must").toString())
                    .as("price must not influence relevance")
                    .doesNotContain("\"price\"")
                    .doesNotContain("listingType");

            assertThat(bool.path("filter").toString())
                    .contains("\"price\"").contains("listingType").contains("propertyType");
        }

        @Test
        @DisplayName("the newer filters are unscored too")
        void newFiltersStayUnscored() {
            SearchRequest req = request()
                    .q("koramangala")
                    .minBathrooms(2)
                    .maxAgeYears(5)
                    .maxPricePerSqft("8000")
                    .minImageCount(3)
                    .newInLastDays(7)
                    .build();

            JsonNode bool = boolNode(toJson(builder.build(req)));

            // The same rule the older filters follow. Easy to break by adding a
            // clause to the wrong builder, and invisible unless something asserts it.
            assertThat(bool.path("must").toString())
                    .doesNotContain("bathrooms")
                    .doesNotContain("ageYears")
                    .doesNotContain("pricePerSqft")
                    .doesNotContain("imageCount");

            String filter = bool.path("filter").toString();
            assertThat(filter)
                    .contains("bathrooms").contains("ageYears")
                    .contains("pricePerSqft").contains("imageCount");
            assertThat(filter)
                    .as("relative date maths belongs to Elasticsearch, not to a value baked in at build time")
                    .contains("now-7d/d");
        }

        @Test
        @DisplayName("not-top-floor reads a precomputed field rather than running a script")
        void notTopFloorAvoidsScriptQueries() {
            String json = toJson(builder.build(request().notTopFloor().notGroundFloor().build()))
                    .toString();

            assertThat(json).contains("topFloor");
            // A script query cannot live in the node query cache, which is the
            // whole reason filters are kept out of the scoring clause.
            assertThat(json)
                    .as("no per-document scripting on a filter path")
                    .doesNotContain("\"script\"");
        }

        @Test
        @DisplayName("availability accepts listings that never stated a date")
        void availableByKeepsUndatedListings() {
            String json = toJson(builder.build(
                    request().availableBy(java.time.LocalDate.of(2026, 9, 1)).build())).toString();

            assertThat(json).contains("availableFrom");
            // Sellers routinely leave the field empty to mean "available now".
            // Treating that as "unknown, therefore exclude" would hide good listings.
            assertThat(json).contains("exists");
        }

        @Test
        @DisplayName("boosts are multiplicative and capped")
        void boostsAreMultiplicativeAndCapped() {
            String json = toJson(builder.build(request().q("villa").build()))
                    .path("function_score").toString();

            assertThat(json).contains("\"boost_mode\":\"multiply\"");
            assertThat(json).contains("max_boost");
            assertThat(json).contains("verified");
        }
    }

    @Nested
    @DisplayName("filters")
    class Filters {

        @Test
        @DisplayName("multiple amenities are ANDed as separate clauses")
        void amenitiesAreAnded() {
            JsonNode filters = filtersOf(request()
                    .amenities(Amenity.PARKING, Amenity.LIFT, Amenity.GYM)
                    .build());

            assertThat(filters.findValues("amenities"))
                    .as("three ticked amenities must all be required, not any-of")
                    .hasSize(3);
        }

        @Test
        @DisplayName("city is lowercased to match the keyword normaliser")
        void cityIsLowercased() {
            assertThat(filtersOf(request().city("Bengaluru").build()).toString())
                    .contains("bengaluru")
                    .doesNotContain("Bengaluru");
        }

        @Test
        @DisplayName("a city matches by canonical slug or by name, whatever the case (BE2-01)")
        void cityMatchesSlugOrName() {
            String upper = filtersOf(request().city("BENGALURU").build()).toString();
            String name = filtersOf(request().city("Bengaluru").build()).toString();
            String slug = filtersOf(request().city("bengaluru").build()).toString();

            assertThat(upper).isEqualTo(name).isEqualTo(slug);
            assertThat(slug).contains("\"citySlug\"").contains("\"city\"");
        }

        @Test
        @DisplayName("a multi-word city name matches its hyphenated slug")
        void multiWordCityUsesTheSlug() {
            assertThat(filtersOf(request().city("New Delhi").build()).toString())
                    .contains("\"new-delhi\"").contains("\"new delhi\"");
        }

        @Test
        @DisplayName("sellerType filters on the indexed seller type (F-19)")
        void sellerTypeFilter() {
            assertThat(filtersOf(request().sellerType(com.nivas.contracts.listing.SellerType.OWNER).build())
                    .toString()).contains("sellerType").contains("OWNER");
            assertThat(filtersOf(request().build()).toString()).doesNotContain("sellerType");
        }

        @Test
        @DisplayName("the top bedroom bucket becomes an open-ended range")
        void topBedroomBucketIsOpenEnded() {
            String filters = filtersOf(request().bedrooms((short) 2, (short) 4).build()).toString();

            assertThat(filters).contains("bedrooms");
            assertThat(filters)
                    .as("4 BHK should mean 4 or more, so a range clause is expected")
                    .contains("gte");
        }

        @Test
        @DisplayName("a point and radius produce a geo_distance filter")
        void geoDistanceFilter() {
            assertThat(filtersOf(request().point(12.9352, 77.6245, 5.0).build()).toString())
                    .contains("geo_distance")
                    .contains("5.0km");
        }

        @Test
        @DisplayName("a bounding box wins over a point when both are supplied")
        void boundingBoxWinsOverPoint() {
            String filters = filtersOf(request()
                    .point(12.9352, 77.6245, 5.0)
                    .boundingBox(13.1, 77.5, 12.8, 77.8)
                    .build()).toString();

            assertThat(filters).contains("geo_bounding_box");
            assertThat(filters)
                    .as("the viewport the user is looking at should take precedence")
                    .doesNotContain("geo_distance");
        }

        @Test
        @DisplayName("verifiedOnly adds a term filter")
        void verifiedOnlyFilter() {
            assertThat(filtersOf(request().verifiedOnly(true).build()).toString())
                    .contains("verified");
        }
    }

    @Nested
    @DisplayName("sorting")
    class Sorting {

        @Test
        @DisplayName("a deterministic tiebreak is always appended")
        void tiebreakIsAlwaysPresent() {
            for (SortOption option : SortOption.values()) {
                List<SortOptions> sorts = builder.sortOptions(request().sort(option).build());

                assertThat(sorts).hasSizeGreaterThanOrEqualTo(2);
                assertThat(toJson(sorts.get(sorts.size() - 1)).toString())
                        .as("%s must end with an id tiebreak so paging is stable", option)
                        .contains("\"id\"");
            }
        }

        @Test
        @DisplayName("distance sort falls back to relevance without a point")
        void distanceWithoutPointFallsBack() {
            String json = toJson(builder.sortOptions(request().sort(SortOption.DISTANCE).build())
                    .get(0)).toString();

            assertThat(json).contains("_score");
            assertThat(json).doesNotContain("_geo_distance");
        }

        @Test
        @DisplayName("distance sort asks Elasticsearch for kilometres")
        void distanceSortUsesKilometres() {
            SearchRequest req = request()
                    .point(12.9352, 77.6245, 5.0)
                    .sort(SortOption.DISTANCE)
                    .build();

            assertThat(toJson(builder.sortOptions(req).get(0)).toString())
                    .contains("_geo_distance")
                    .contains("km");
        }

        @Test
        @DisplayName("price sort maps to the price field ascending")
        void priceSort() {
            assertThat(toJson(builder.sortOptions(request().sort(SortOption.PRICE_ASC).build()).get(0))
                    .toString())
                    .contains("\"price\"")
                    .contains("asc");
        }

        @Test
        @DisplayName("default sort is newest without text and relevance with it")
        void defaultSortDependsOnText() {
            assertThat(request().build().effectiveSort()).isEqualTo(SortOption.NEWEST);
            assertThat(request().q("villa").build().effectiveSort()).isEqualTo(SortOption.RELEVANCE);
        }
    }

    @Test
    @DisplayName("facets cover every filterable dimension plus price stats")
    void aggregationsCoverFilters() {
        assertThat(builder.aggregations()).containsKeys(
                "propertyType", "bedrooms", "furnishing", "localityName", "amenities", "verified",
                "priceStats", "localities", "priceMedian");
    }

    @Test
    @DisplayName("the localities facet is keyed by slug and carries the url slug and name (BE2-01)")
    void localitiesFacetIsKeyedBySlug() {
        JsonNode localities = toJson(builder.aggregations().get("localities"));
        assertThat(localities.path("terms").path("field").asText()).isEqualTo("localitySlug");
        assertThat(localities.path("aggregations").path("urlSlug").path("terms").path("field").asText())
                .isEqualTo("localityUrlSlug");
        assertThat(localities.path("aggregations").path("name").path("terms").path("field").asText())
                .isEqualTo("localityName");
        assertThat(toJson(builder.aggregations().get("priceMedian")).path("percentiles").path("field").asText())
                .isEqualTo("price");
    }
}
