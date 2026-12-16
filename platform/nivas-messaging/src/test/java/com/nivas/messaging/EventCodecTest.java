package com.nivas.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Round-2 contract changes are additive: an event written before a field existed
 * still parses, and an event carrying a field this consumer does not know yet
 * still parses. Both rules are enforced by the codec itself, so the tests run it
 * on a deliberately strict mapper.
 */
class EventCodecTest {

    /** Strict on both counts, like a plain Jackson 3 mapper with unknown-property failures switched on. */
    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private final EventCodec codec = new EventCodec(STRICT, "test-producer");

    private String envelope(String type, String payloadJson) {
        return """
                {"eventId":"%s","type":"%s","aggregateId":"a-1","aggregateVersion":3,
                 "occurredAt":"2026-12-16T10:00:00Z","producer":"old-service","payload":%s}
                """.formatted(UUID.randomUUID(), type, payloadJson);
    }

    private <T> T parse(String type, String payloadJson, Class<T> payloadType) {
        EventEnvelope envelope = codec.read(envelope(type, payloadJson));
        return codec.payload(envelope, payloadType);
    }

    @Test
    @DisplayName("the codec keeps FAIL_ON_UNKNOWN_PROPERTIES and FAIL_ON_NULL_FOR_PRIMITIVES off, whatever mapper it is given")
    void toleranceIsPinned() {
        assertThat(STRICT.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isTrue();
        assertThat(codec.objectMapper().isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isFalse();
        assertThat(codec.objectMapper().isEnabled(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)).isFalse();
    }

    @Test
    @DisplayName("an unknown field in the envelope itself is ignored; a broken envelope is still malformed")
    void envelopeTolerance() {
        String json = envelope(EventTypes.LISTING_CHANGED, "{}").replace("\"aggregateId\"",
                "\"traceparent\":\"00-abc\",\"aggregateId\"");
        assertThat(codec.read(json).type()).isEqualTo(EventTypes.LISTING_CHANGED);

        assertThatThrownBy(() -> codec.read("{not json"))
                .isInstanceOf(EventCodec.MalformedEventException.class);
        assertThatThrownBy(() -> codec.read("{\"type\":\"listing.changed\"}"))
                .isInstanceOf(EventCodec.MalformedEventException.class);
    }

    @Nested
    @DisplayName("ListingSnapshot")
    class ListingSnapshots {

        /** A snapshot as listing-service wrote it before round 2. */
        static final String PRE_CHANGE = """
                {"id":"19574e64-c30e-413e-8464-0b9e785fc5af","version":4,
                 "ownerId":"5d6c1a52-0d7e-4c55-9f3c-1d2e3f4a5b6c","status":"ACTIVE",
                 "title":"Sunlit 3 BHK","description":"Near the metro","listingType":"SALE",
                 "propertyType":"INDEPENDENT_HOUSE","amenities":["LIFT","PARKING"],
                 "bedrooms":3,"price":15400000,"priceNegotiable":false,
                 "localitySlug":"bengaluru-koramangala","localityName":"Koramangala","city":"Bengaluru",
                 "state":"Karnataka","pincode":"560034","addressLine":"12 4th Cross",
                 "latitude":12.93456,"longitude":77.62678,"verified":false,"viewCount":10,
                 "imageCount":2,"qualityScore":70,"publishedAt":"2026-12-10T09:00:00Z"}
                """;

        @Test
        @DisplayName("a pre-change snapshot parses with the new fields defaulted")
        void preChange() {
            ListingSnapshot s = parse(EventTypes.LISTING_CHANGED, PRE_CHANGE, ListingSnapshot.class);

            assertThat(s.title()).isEqualTo("Sunlit 3 BHK");
            assertThat(s.addressLine()).isEqualTo("12 4th Cross");
            assertThat(s.latitude()).isEqualTo(12.93456);
            assertThat(s.ref()).isNull();
            assertThat(s.slug()).isNull();
            assertThat(s.citySlug()).isNull();
            assertThat(s.localityUrlSlug()).isNull();
            assertThat(s.sellerType()).isNull();
            assertThat(s.addressVisibility()).isNull();
            assertThat(s.contactPreference()).isEqualTo(ContactPreference.PHONE_AND_ENQUIRY);
            assertThat(s.conquestOptOut()).isFalse();
        }

        @Test
        @DisplayName("a post-change snapshot with an extra unknown field parses with every new field")
        void postChangeWithUnknownField() {
            String json = PRE_CHANGE.replace("\"publishedAt\"", """
                    "ref":"k7m2x9qa","slug":"3-bhk-independent-house-for-sale-in-koramangala-bengaluru",
                    "citySlug":"bengaluru","localityUrlSlug":"koramangala","sellerType":"AGENT",
                    "addressVisibility":"PUBLIC","contactPreference":"ENQUIRY_ONLY","conquestOptOut":true,
                    "someFutureField":{"nested":[1,2]},"publishedAt\"""");

            ListingSnapshot s = parse(EventTypes.LISTING_CHANGED, json, ListingSnapshot.class);

            assertThat(s.ref()).isEqualTo("k7m2x9qa");
            assertThat(s.slug()).isEqualTo("3-bhk-independent-house-for-sale-in-koramangala-bengaluru");
            assertThat(s.citySlug()).isEqualTo("bengaluru");
            assertThat(s.localityUrlSlug()).isEqualTo("koramangala");
            assertThat(s.sellerType()).isEqualTo(SellerType.AGENT);
            assertThat(s.addressVisibility()).isEqualTo(AddressVisibility.PUBLIC);
            assertThat(s.contactPreference()).isEqualTo(ContactPreference.ENQUIRY_ONLY);
            assertThat(s.conquestOptOut()).isTrue();
            assertThat(s.addressLine()).isEqualTo("12 4th Cross");
            assertThat(s.latitude()).isEqualTo(12.93456);
        }

        @Test
        @DisplayName("a PRIVATE address is the public projection: no address line, position rounded to 2 dp")
        void privateAddressIsProjected() {
            String json = PRE_CHANGE.replace("\"publishedAt\"", "\"addressVisibility\":\"PRIVATE\",\"publishedAt\"");

            ListingSnapshot s = parse(EventTypes.LISTING_CHANGED, json, ListingSnapshot.class);

            assertThat(s.addressLine()).isNull();
            assertThat(s.latitude()).isEqualTo(12.93);
            assertThat(s.longitude()).isEqualTo(77.63);
            assertThat(s.pincode()).isEqualTo("560034");
        }

        @Test
        @DisplayName("round trip through the codec keeps every new field")
        void roundTrip() {
            ListingSnapshot original = sample(AddressVisibility.PRIVATE);

            EventEnvelope written = codec.envelope(EventTypes.LISTING_CHANGED, original.id().toString(),
                    original.version(), original);
            ListingSnapshot read = codec.payload(codec.read(codec.write(written)), ListingSnapshot.class);

            assertThat(read).isEqualTo(original);
            assertThat(read.addressLine()).isNull();
            assertThat(read.latitude()).isEqualTo(12.94);
        }

        @Test
        @DisplayName("the pre-round-2 constructor still compiles and defaults the new fields")
        @SuppressWarnings("deprecation")
        void legacyConstructor() {
            ListingSnapshot s = new ListingSnapshot(UUID.randomUUID(), 1, UUID.randomUUID(), PropertyStatus.ACTIVE,
                    "t", null, ListingType.RENT, PropertyType.APARTMENT, null, null, null, null, List.of(),
                    (short) 2, null, null, null, null, null, null, null, BigDecimal.TEN, null, null, null, null,
                    false, null, null, null, "Pune", null, null, "1 Road", 18.5204, 73.8567, null, false, 0, 0,
                    null, 0, null, null, null, null, null);

            assertThat(s.ref()).isNull();
            assertThat(s.contactPreference()).isEqualTo(ContactPreference.PHONE_AND_ENQUIRY);
            assertThat(s.conquestOptOut()).isFalse();
            assertThat(s.addressLine()).isEqualTo("1 Road");
            assertThat(s.latitude()).isEqualTo(18.5204);
        }

        private ListingSnapshot sample(AddressVisibility visibility) {
            Instant now = Instant.parse("2026-12-16T14:06:43Z");
            return new ListingSnapshot(UUID.randomUUID(), 7, UUID.randomUUID(), PropertyStatus.ACTIVE,
                    "Sunlit 3 BHK", "d", ListingType.SALE, PropertyType.INDEPENDENT_HOUSE, null, null, null, null,
                    List.of(), (short) 3, (short) 3, (short) 1, (short) 1, (short) 2, (short) 5, 1314, 1500,
                    new BigDecimal("15400000"), new BigDecimal("11719.94"), null, null, null, false,
                    UUID.randomUUID(), "bengaluru-koramangala", "Koramangala", "Bengaluru", "Karnataka", "560034",
                    "12 4th Cross", 12.93812, 77.62567, null, false, 0, 2, null, 80, null, now, null, now, now,
                    "k7m2x9qa", "3-bhk-independent-house-for-sale-in-koramangala-bengaluru", "bengaluru",
                    "koramangala", SellerType.OWNER, visibility, ContactPreference.PHONE_AND_ENQUIRY, false);
        }
    }
}
