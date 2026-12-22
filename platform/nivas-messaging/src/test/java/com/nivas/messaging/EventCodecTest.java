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
import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.events.PromotionEvent;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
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

    @Nested
    @DisplayName("LeadEvent")
    class LeadEvents {

        static final String PRE_CHANGE = """
                {"leadId":"0b1f2e3d-4c5b-4a69-8877-665544332211","listingId":"19574e64-c30e-413e-8464-0b9e785fc5af",
                 "ownerId":"5d6c1a52-0d7e-4c55-9f3c-1d2e3f4a5b6c","seekerId":null,"status":"NEW",
                 "listingTitle":"Flat","city":"Pune","createdAt":"2026-12-16T10:00:00Z",
                 "firstRespondedAt":null,"version":1}
                """;

        @Test
        @DisplayName("a pre-change lead parses as an ENQUIRY, phone not verified, no token")
        void preChange() {
            LeadEvent e = parse(EventTypes.LEAD_CREATED, PRE_CHANGE, LeadEvent.class);

            assertThat(e.status()).isEqualTo("NEW");
            assertThat(e.version()).isEqualTo(1);
            assertThat(e.source()).isEqualTo(LeadEvent.Source.ENQUIRY);
            assertThat(e.phoneVerified()).isFalse();
            assertThat(e.promotionToken()).isNull();
        }

        @Test
        @DisplayName("a post-change lead with an extra unknown field parses with every new field")
        void postChangeWithUnknownField() {
            String json = PRE_CHANGE.replace("\"version\":1", """
                    "version":1,"source":"CONTACT_REVEAL","phoneVerified":true,
                    "promotionToken":"v1.eyJ1IjoicHJvbW8ifQ.c2ln","channelHint":"web\"""");

            LeadEvent e = parse(EventTypes.LEAD_CREATED, json, LeadEvent.class);

            assertThat(e.source()).isEqualTo(LeadEvent.Source.CONTACT_REVEAL);
            assertThat(e.phoneVerified()).isTrue();
            assertThat(e.promotionToken()).isEqualTo("v1.eyJ1IjoicHJvbW8ifQ.c2ln");
        }

        @Test
        @DisplayName("a promotion token longer than 512 characters is dropped, not passed on")
        void oversizedTokenDropped() {
            UUID id = UUID.randomUUID();
            Instant now = Instant.now();
            String atLimit = "v".repeat(LeadEvent.MAX_PROMOTION_TOKEN_LENGTH);

            assertThat(new LeadEvent(id, id, id, null, "NEW", "t", "Pune", now, null, 1,
                    LeadEvent.Source.ENQUIRY, true, atLimit).promotionToken()).isEqualTo(atLimit);
            assertThat(new LeadEvent(id, id, id, null, "NEW", "t", "Pune", now, null, 1,
                    LeadEvent.Source.ENQUIRY, true, atLimit + "x").promotionToken()).isNull();
        }

        @Test
        @DisplayName("round trip through the codec keeps every new field")
        void roundTrip() {
            UUID id = UUID.randomUUID();
            LeadEvent original = new LeadEvent(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "NEW",
                    "Flat", "Pune", Instant.parse("2026-12-16T10:00:00Z"), null, 2,
                    LeadEvent.Source.CONTACT_REVEAL, true, "v1.a.b");

            EventEnvelope written = codec.envelope(EventTypes.LEAD_CREATED, original.listingId().toString(), 0,
                    original);

            assertThat(codec.payload(codec.read(codec.write(written)), LeadEvent.class)).isEqualTo(original);
        }

        @Test
        @DisplayName("the pre-round-2 constructor still compiles and defaults the new fields")
        @SuppressWarnings("deprecation")
        void legacyConstructor() {
            UUID id = UUID.randomUUID();
            LeadEvent e = new LeadEvent(id, id, id, null, "NEW", "t", "Pune", Instant.now(), null, 1);

            assertThat(e.source()).isEqualTo(LeadEvent.Source.ENQUIRY);
            assertThat(e.phoneVerified()).isFalse();
            assertThat(e.promotionToken()).isNull();
        }
    }

    @Nested
    @DisplayName("UserChanged")
    class UserChanges {

        static final String PRE_CHANGE = """
                {"userId":"5d6c1a52-0d7e-4c55-9f3c-1d2e3f4a5b6c","email":"agent@example.test",
                 "fullName":"Ravi Kumar","phone":"+919800000000","phoneVerified":true,"role":"AGENT",
                 "enabled":true}
                """;

        @Test
        @DisplayName("a pre-change user parses with email not verified and no agent fields")
        void preChange() {
            UserChanged u = parse(EventTypes.USER_UPDATED, PRE_CHANGE, UserChanged.class);

            assertThat(u.role()).isEqualTo(Role.AGENT);
            assertThat(u.enabled()).isTrue();
            assertThat(u.emailVerified()).isFalse();
            assertThat(u.agencyName()).isNull();
            assertThat(u.agentReraNumber()).isNull();
            assertThat(u.agentReraState()).isNull();
            assertThat(u.deleted()).isFalse();
        }

        @Test
        @DisplayName("a missing boolean binds as false rather than failing the event")
        void missingPrimitiveIsDefault() {
            UserChanged u = parse(EventTypes.USER_UPDATED, PRE_CHANGE.replace("\"enabled\":true", "\"x\":1"),
                    UserChanged.class);

            assertThat(u.enabled()).isFalse();
        }

        @Test
        @DisplayName("a post-change user with an extra unknown field parses with every new field")
        void postChangeWithUnknownField() {
            String json = PRE_CHANGE.replace("\"enabled\":true", """
                    "enabled":false,"emailVerified":true,"agencyName":"Kumar Realty",
                    "agentReraNumber":"PRM/KA/RERA/1251/309/AG/180601/001","agentReraState":"Karnataka",
                    "avatarUrl":"https://example.test/a.png\"""");

            UserChanged u = parse(EventTypes.USER_UPDATED, json, UserChanged.class);

            assertThat(u.enabled()).isFalse();
            assertThat(u.emailVerified()).isTrue();
            assertThat(u.agencyName()).isEqualTo("Kumar Realty");
            assertThat(u.agentReraNumber()).isEqualTo("PRM/KA/RERA/1251/309/AG/180601/001");
            assertThat(u.agentReraState()).isEqualTo("Karnataka");
        }

        @Test
        @DisplayName("round trip and the pre-round-2 constructor")
        @SuppressWarnings("deprecation")
        void roundTripAndLegacy() {
            UserChanged original = new UserChanged(UUID.randomUUID(), "a@example.test", "A B", null, false,
                    Role.AGENT, false, true, "Agency", "RERA-1", "Maharashtra", true);
            EventEnvelope written = codec.envelope(EventTypes.USER_UPDATED, original.userId().toString(), 0,
                    original);
            assertThat(codec.payload(codec.read(codec.write(written)), UserChanged.class)).isEqualTo(original);

            UserChanged legacy = new UserChanged(original.userId(), "a@example.test", "A B", null, false,
                    Role.OWNER, true);
            assertThat(legacy.emailVerified()).isFalse();
            assertThat(legacy.agencyName()).isNull();
            assertThat(legacy.deleted()).isFalse();
        }
    }

    @Nested
    @DisplayName("PromotionEvent")
    class PromotionEvents {

        /** The first shape in the design (tech-design A3.2), before dedupeKey was added. */
        static final String WITHOUT_DEDUPE_KEY = """
                {"eventId":"8d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f","placementId":"0b1f2e3d-4c5b-4a69-8877-665544332211",
                 "surface":"ALERT_EMAIL","listingId":"19574e64-c30e-413e-8464-0b9e785fc5af","scopeKey":"",
                 "type":"IMPRESSION","channel":"EMAIL","occurredAt":"2026-12-16T10:00:00Z"}
                """;

        @Test
        @DisplayName("the topic and event type are fixed")
        void names() {
            assertThat(Topics.PROMOTION).isEqualTo("nivas.promotion.v1");
            assertThat(EventTypes.PROMOTION_RECORDED).isEqualTo("promotion.recorded");
        }

        @Test
        @DisplayName("an event without dedupeKey parses and de-duplicates on its event id")
        void withoutDedupeKey() {
            PromotionEvent e = parse(EventTypes.PROMOTION_RECORDED, WITHOUT_DEDUPE_KEY, PromotionEvent.class);

            assertThat(e.surface()).isEqualTo("ALERT_EMAIL");
            assertThat(e.scopeKey()).isEmpty();
            assertThat(e.type()).isEqualTo(PromotionEvent.Type.IMPRESSION);
            assertThat(e.channel()).isEqualTo(PromotionEvent.Channel.EMAIL);
            assertThat(e.dedupeKey()).isNull();
            assertThat(e.effectiveDedupeKey()).isEqualTo("8d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f");
        }

        @Test
        @DisplayName("an event with dedupeKey and an extra unknown field parses; the delivery id is the key")
        void withDedupeKeyAndUnknownField() {
            String json = WITHOUT_DEDUPE_KEY.replace("\"occurredAt\"",
                    "\"dedupeKey\":\"delivery-42\",\"campaign\":\"x\",\"occurredAt\"");

            PromotionEvent e = parse(EventTypes.PROMOTION_RECORDED, json, PromotionEvent.class);

            assertThat(e.dedupeKey()).isEqualTo("delivery-42");
            assertThat(e.effectiveDedupeKey()).isEqualTo("delivery-42");
        }

        @Test
        @DisplayName("round trip through the codec")
        void roundTrip() {
            PromotionEvent original = new PromotionEvent(UUID.randomUUID(), UUID.randomUUID(), "SEARCH_TOP",
                    UUID.randomUUID(), "bengaluru", PromotionEvent.Type.CLICK, PromotionEvent.Channel.WEB,
                    Instant.parse("2026-12-16T10:00:00Z"), null);
            EventEnvelope written = codec.envelope(EventTypes.PROMOTION_RECORDED,
                    original.placementId().toString(), 0, original);

            assertThat(codec.payload(codec.read(codec.write(written)), PromotionEvent.class)).isEqualTo(original);
        }
    }
}
