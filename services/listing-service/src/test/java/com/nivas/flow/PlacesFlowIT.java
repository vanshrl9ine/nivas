package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.identity.Role;
import com.nivas.place.PlaceDirectory;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * The places registry against a migrated database (§3.1; UAT-002, UAT-114,
 * UAT-126): the eight seeded cities with lowercase slugs, the one-hour cache
 * headers with a registry-version ETag and 304, the resolver's OK / MOVED /
 * 404 / 400 answers, URL slugs for localities, and {@code /internal/places}
 * behind a service token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class PlacesFlowIT {

    private static final String CACHE = "public, max-age=3600";
    private static final String ETAG = "^W/\"places-v\\d+\"$";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlaceDirectory places;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
    }

    @Test
    void citiesAreTheSeededOnesWithCacheHeaders() {
        ResponseEntity<JsonNode> response = get("/api/v1/places/cities");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        // Jaipur is active with no listings yet (DEC-39).
        assertThat(slugs(response.getBody())).containsExactly("bengaluru", "chennai", "delhi", "gurugram",
                "hyderabad", "jaipur", "mumbai", "noida", "pune");
        JsonNode bengaluru = response.getBody().get(0);
        assertThat(bengaluru.get("name").asString()).isEqualTo("Bengaluru");
        assertThat(bengaluru.get("state").asString()).isEqualTo("Karnataka");
        assertThat(bengaluru.get("latitude").asDouble()).isEqualTo(12.97);
        assertThat(bengaluru.get("longitude").asDouble()).isEqualTo(77.59);
        assertThat(bengaluru.get("active").asBoolean()).isTrue();
        // F-14 (BE1-17): the PIN code prefixes the listing form checks against.
        assertThat(bengaluru.get("pincodePrefixes").valueStream().map(JsonNode::asString))
                .containsExactly("560", "561", "562");
        assertThat(response.getBody().valueStream()).allSatisfy(city -> assertThat(
                city.get("pincodePrefixes").valueStream().map(JsonNode::asString)).isNotEmpty()
                .allMatch(prefix -> prefix.matches("^[1-9][0-9]{2}$")));
        JsonNode jaipur = response.getBody().get(5);
        assertThat(jaipur.get("state").asString()).isEqualTo("Rajasthan");
        assertThat(jaipur.get("pincodePrefixes").valueStream().map(JsonNode::asString))
                .containsExactly("302", "303");
        assertThat(response.getBody().valueStream().map(city -> city.get("slug").asString()))
                .allMatch(slug -> slug.matches("^[a-z0-9]+(-[a-z0-9]+)*$"));
        assertCacheable(response);

        ResponseEntity<String> again = http.get().uri("/api/v1/places/cities")
                .header(HttpHeaders.IF_NONE_MATCH, response.getHeaders().getETag())
                .retrieve().toEntity(String.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        assertThat(again.getBody()).isNull();
        assertThat(again.getHeaders().getCacheControl()).isEqualTo(CACHE);
        assertThat(again.getHeaders().getETag()).isEqualTo(response.getHeaders().getETag());
    }

    @Test
    void localityCityNamesCarryTheSameHeaders() {
        ResponseEntity<JsonNode> response = get("/api/v1/localities/cities");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().valueStream().map(JsonNode::asString)).containsExactly("Bengaluru", "Chennai",
                "Delhi", "Gurugram", "Hyderabad", "Jaipur", "Mumbai", "Noida", "Pune");
        assertCacheable(response);
        assertThat(http.get().uri("/api/v1/localities/cities")
                .header(HttpHeaders.IF_NONE_MATCH, response.getHeaders().getETag())
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
    }

    @Test
    void localitiesOfACityByNameSlugOrAliasHaveUrlSlugs() {
        for (String city : List.of("Bengaluru", "bengaluru", "BANGALORE")) {
            ResponseEntity<JsonNode> response = get("/api/v1/localities?city=" + city);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertCacheable(response);
            JsonNode koramangala = response.getBody().valueStream()
                    .filter(locality -> locality.get("slug").asString().equals("bengaluru-koramangala"))
                    .findFirst().orElseThrow();
            assertThat(koramangala.get("urlSlug").asString()).isEqualTo("koramangala");
            assertThat(koramangala.get("city").asString()).isEqualTo("Bengaluru");
        }
        assertThat(get("/api/v1/localities?city=atlantis").getBody()).isEmpty();

        JsonNode suggestions = get("/api/v1/localities/suggest?city=bengaluru&q=kora").getBody();
        assertThat(suggestions.get(0).get("urlSlug").asString()).isEqualTo("koramangala");
        // F-14 (BE1-17): each suggestion carries its centroid for the map picker.
        assertThat(suggestions.get(0).get("slug").asString()).isEqualTo("bengaluru-koramangala");
        assertThat(suggestions.get(0).get("name").asString()).isEqualTo("Koramangala");
        assertThat(suggestions.valueStream()).allSatisfy(item -> {
            assertThat(item.get("latitude").isNumber()).isTrue();
            assertThat(item.get("longitude").isNumber()).isTrue();
        });
    }

    @ParameterizedTest
    @CsvSource({ "Bengaluru", "BENGALURU", "bengaluru", "' bengaluru '" })
    void resolveIgnoresCaseAndAnswersCanonically(String city) {
        ResponseEntity<JsonNode> response = get("/api/v1/places/resolve?city={city}", city);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body.get("state").asString()).isEqualTo("OK");
        assertThat(body.get("city").get("slug").asString()).isEqualTo("bengaluru");
        assertThat(body.get("city").get("name").asString()).isEqualTo("Bengaluru");
        assertThat(body.get("city").get("state").asString()).isEqualTo("Karnataka");
        assertThat(body.has("locality")).isTrue();
        assertThat(body.get("locality").isNull()).isTrue();
        assertCacheable(response);
    }

    @Test
    void resolveALocalityByItsUrlSlug() {
        JsonNode body = get("/api/v1/places/resolve?city=bengaluru&locality=koramangala").getBody();

        assertThat(body.get("state").asString()).isEqualTo("OK");
        assertThat(body.get("locality").get("slug").asString()).isEqualTo("bengaluru-koramangala");
        assertThat(body.get("locality").get("urlSlug").asString()).isEqualTo("koramangala");
        assertThat(body.get("locality").get("name").asString()).isEqualTo("Koramangala");
        assertThat(body.get("locality").get("latitude").asDouble()).isEqualTo(12.9352);

        JsonNode spaced = get("/api/v1/places/resolve?city=Bengaluru&locality=HSR Layout").getBody();
        assertThat(spaced.get("state").asString()).isEqualTo("OK");
        assertThat(spaced.get("locality").get("urlSlug").asString()).isEqualTo("hsr-layout");
    }

    @ParameterizedTest
    @CsvSource({ "bangalore,bengaluru", "Bangalore,bengaluru", "gurgaon,gurugram", "bombay,mumbai",
            "madras,chennai", "new-delhi,delhi", "New Delhi,delhi" })
    void aliasesAreMoved(String alias, String canonical) {
        ResponseEntity<JsonNode> response = get("/api/v1/places/resolve?city={city}", alias);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("state").asString()).isEqualTo("MOVED");
        assertThat(response.getBody().get("city").get("slug").asString()).isEqualTo(canonical);
        assertThat(response.getBody().get("city").has("name")).isFalse();
        assertThat(response.getBody().get("locality").isNull()).isTrue();
        assertCacheable(response);
    }

    @Test
    void movedCarriesTheCanonicalLocality() {
        JsonNode alias = get("/api/v1/places/resolve?city=Bangalore&locality=Koramangala").getBody();
        assertThat(alias.get("state").asString()).isEqualTo("MOVED");
        assertThat(alias.get("city").get("slug").asString()).isEqualTo("bengaluru");
        assertThat(alias.get("locality").get("urlSlug").asString()).isEqualTo("koramangala");
        assertThat(alias.get("locality").has("slug")).isFalse();

        // The global key names the place, but not by its URL slug.
        JsonNode global = get("/api/v1/places/resolve?city=bengaluru&locality=bengaluru-koramangala").getBody();
        assertThat(global.get("state").asString()).isEqualTo("MOVED");
        assertThat(global.get("locality").get("urlSlug").asString()).isEqualTo("koramangala");
    }

    @Test
    void unknownPlacesAre404AndAMissingCityIs400() {
        ResponseEntity<JsonNode> atlantis = get("/api/v1/places/resolve?city=atlantis");
        assertThat(atlantis.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(atlantis.getHeaders().getContentType().toString()).startsWith("application/problem+json");
        assertThat(atlantis.getBody().get("code").asString()).isEqualTo("place_not_found");
        assertThat(atlantis.getBody().get("detail").asString()).isEqualTo("No city called atlantis");

        ResponseEntity<JsonNode> locality = get("/api/v1/places/resolve?city=bengaluru&locality=zz-nowhere");
        assertThat(locality.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(locality.getBody().get("code").asString()).isEqualTo("place_not_found");
        assertThat(locality.getBody().get("detail").asString()).isEqualTo("No locality called zz-nowhere in Bengaluru");

        // A locality of another city is not in this one.
        assertThat(get("/api/v1/places/resolve?city=mumbai&locality=koramangala").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/v1/places/resolve?city=mumbai&locality=bengaluru-koramangala").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        for (String query : List.of("", "?city=", "?locality=koramangala")) {
            ResponseEntity<JsonNode> missing = get("/api/v1/places/resolve" + query);
            assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(missing.getBody().get("code").asString()).isEqualTo("invalid_parameter");
        }
        assertThat(get("/api/v1/places/resolve?city=" + "a".repeat(121)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void internalPlacesNeedsAServiceToken() {
        assertThat(http.get().uri("/internal/places").retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        String user = TestTokens.bearer(TestTokens.user(java.util.UUID.randomUUID(), Role.OWNER));
        assertThat(http.get().uri("/internal/places").header("Authorization", user)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        String service = TestTokens.bearer(TestTokens.service("search-service"));
        ResponseEntity<JsonNode> response = http.get().uri("/internal/places").header("Authorization", service)
                .retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body.get("version").asLong()).isEqualTo(places.version());
        assertThat(slugs(body.get("cities"))).containsExactly("bengaluru", "chennai", "delhi", "gurugram",
                "hyderabad", "jaipur", "mumbai", "noida", "pune");
        assertThat(body.get("cities").get(0).get("active").asBoolean()).isTrue();
        assertThat(body.get("localities").size()).isGreaterThanOrEqualTo(30);
        assertThat(body.get("localities").valueStream()).allSatisfy(locality -> {
            assertThat(locality.get("urlSlug").asString()).matches("^[a-z0-9]+(-[a-z0-9]+)*$");
            assertThat(locality.get("slug").asString())
                    .isEqualTo(locality.get("citySlug").asString() + "-" + locality.get("urlSlug").asString());
        });
        assertThat(body.get("aliases").valueStream()
                .map(alias -> alias.get("alias").asString() + ">" + alias.get("citySlug").asString()))
                .containsExactlyInAnyOrder("bangalore>bengaluru", "bombay>mumbai", "gurgaon>gurugram",
                        "madras>chennai", "new-delhi>delhi");

        // A public endpoint does not reject a service token (search calls the resolver with one).
        assertThat(http.get().uri("/api/v1/places/resolve?city=bangalore").header("Authorization", service)
                .retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void aNewLocalityIsAttachedToItsCityAndMovesTheVersion() {
        ResponseEntity<JsonNode> before = get("/api/v1/places/cities");
        long versionBefore = places.version();
        try {
            // Written the old way, with neither city_id nor url_slug, and a lowercase city.
            jdbc.update("""
                    INSERT INTO localities (slug, name, city, state, latitude, longitude)
                    VALUES ('pune-qa-places-flow', 'QA Places Flow', 'pune', 'Maharashtra', 18.5, 73.8)
                    """);
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT l.city, l.url_slug, c.slug AS city_slug FROM localities l "
                            + "JOIN cities c ON c.id = l.city_id WHERE l.slug = 'pune-qa-places-flow'");
            assertThat(row).containsEntry("city", "Pune").containsEntry("url_slug", "qa-places-flow")
                    .containsEntry("city_slug", "pune");

            places.refreshIfChanged();
            assertThat(places.version()).isGreaterThan(versionBefore);
            assertThat(get("/api/v1/places/resolve?city=pune&locality=qa-places-flow").getBody()
                    .get("state").asString()).isEqualTo("OK");

            // The old ETag no longer matches: a full answer with the new one.
            ResponseEntity<String> after = http.get().uri("/api/v1/places/cities")
                    .header(HttpHeaders.IF_NONE_MATCH, before.getHeaders().getETag())
                    .retrieve().toEntity(String.class);
            assertThat(after.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(after.getHeaders().getETag()).isNotEqualTo(before.getHeaders().getETag());

            // A locality naming a city not yet registered registers it.
            jdbc.update("""
                    INSERT INTO localities (slug, name, city, state)
                    VALUES ('qa-new-town-centre', 'Centre', 'QA New Town', 'Kerala')
                    """);
            assertThat(jdbc.queryForObject("SELECT slug FROM cities WHERE name = 'QA New Town'", String.class))
                    .isEqualTo("qa-new-town");
            assertThat(jdbc.queryForObject(
                    "SELECT url_slug FROM localities WHERE slug = 'qa-new-town-centre'", String.class))
                    .isEqualTo("centre");
        } finally {
            jdbc.update("DELETE FROM localities WHERE slug IN ('pune-qa-places-flow', 'qa-new-town-centre')");
            jdbc.update("DELETE FROM cities WHERE slug = 'qa-new-town'");
            places.refreshIfChanged();
        }
        assertThat(slugs(get("/api/v1/places/cities").getBody())).doesNotContain("qa-new-town");
    }

    private ResponseEntity<JsonNode> get(String uri, Object... variables) {
        return http.get().uri(uri, variables).retrieve().toEntity(JsonNode.class);
    }

    private static List<String> slugs(JsonNode cities) {
        return cities.valueStream().map(city -> city.get("slug").asString()).toList();
    }

    private static void assertCacheable(ResponseEntity<?> response) {
        assertThat(response.getHeaders().getCacheControl()).isEqualTo(CACHE);
        assertThat(response.getHeaders().getETag()).matches(ETAG);
    }
}
