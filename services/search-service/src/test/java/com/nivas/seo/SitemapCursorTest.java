package com.nivas.seo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.nivas.web.SearchApiException;

import co.elastic.clients.elasticsearch._types.FieldValue;

/** BE2-03: the buckets cursor round-trips and anything else is a 400, never a 500. */
class SitemapCursorTest {

    @Test
    void aCursorRoundTripsIncludingMissingValues() {
        Map<String, FieldValue> key = new LinkedHashMap<>();
        key.put("listingType", FieldValue.of("RENT"));
        key.put("propertyType", FieldValue.of("OFFICE"));
        key.put("bedrooms", FieldValue.NULL);
        key.put("sellerType", FieldValue.of("AGENT"));
        key.put("citySlug", FieldValue.of("bengaluru"));
        key.put("localitySlug", FieldValue.NULL);

        String cursor = SitemapBucketsService.encode(key);

        assertThat(cursor).matches("[A-Za-z0-9_-]+");
        Map<String, FieldValue> decoded = SitemapBucketsService.decode(cursor);
        assertThat(decoded.get("listingType").stringValue()).isEqualTo("RENT");
        assertThat(decoded.get("bedrooms").isNull()).isTrue();
        assertThat(decoded.get("localitySlug").isNull()).isTrue();
        assertThat(SitemapBucketsService.decode(null)).isNull();
        assertThat(SitemapBucketsService.decode("")).isNull();
    }

    @Test
    void numbersStayNumbers() {
        Map<String, FieldValue> key = new LinkedHashMap<>();
        key.put("listingType", FieldValue.of("RENT"));
        key.put("propertyType", FieldValue.of("APARTMENT"));
        key.put("bedrooms", FieldValue.of(2));
        key.put("sellerType", FieldValue.of("OWNER"));
        key.put("citySlug", FieldValue.of("pune"));
        key.put("localitySlug", FieldValue.of("pune-baner"));

        assertThat(SitemapBucketsService.decode(SitemapBucketsService.encode(key)).get("bedrooms").longValue())
                .isEqualTo(2);
    }

    @Test
    void foreignCursorsAreInvalidParameters() {
        for (String bad : new String[] { "not-a-cursor", "%%%",
                Base64.getUrlEncoder().encodeToString("[1,2]".getBytes()),
                Base64.getUrlEncoder().encodeToString("{\"listingType\":\"RENT\"}".getBytes()),
                "x".repeat(3000) }) {
            assertThatThrownBy(() -> SitemapBucketsService.decode(bad))
                    .isInstanceOfSatisfying(SearchApiException.class,
                            e -> assertThat(e.getCode()).isEqualTo("invalid_parameter"));
        }
    }
}
