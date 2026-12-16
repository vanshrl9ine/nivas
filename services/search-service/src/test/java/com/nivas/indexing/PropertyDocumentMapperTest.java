package com.nivas.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.AddressVisibility;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.places.PlacesClient;
import com.nivas.search.PropertySummaryMapper;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.PropertySummary;

/** BE2-01: the round-2 snapshot fields reach the index, and missing ones are derived safely. */
class PropertyDocumentMapperTest {

    private final PlacesClient places = new PlacesClient(null, Clock.systemUTC(), Duration.ofMinutes(5));
    private final PropertyDocumentMapper mapper = new PropertyDocumentMapper(places);

    @Test
    void roundTwoFieldsAreIndexedAsSent() {
        ListingSnapshot s = snapshot("Bengaluru", "bengaluru-koramangala", "k7m2x9qa",
                "2-bhk-apartment-for-rent-in-koramangala-bengaluru", "bengaluru", "koramangala",
                SellerType.AGENT, AddressVisibility.PUBLIC, true);

        PropertyDocument doc = mapper.toDocument(s);

        assertThat(doc.getRef()).isEqualTo("k7m2x9qa");
        assertThat(doc.getSlug()).isEqualTo("2-bhk-apartment-for-rent-in-koramangala-bengaluru");
        assertThat(doc.getCitySlug()).isEqualTo("bengaluru");
        assertThat(doc.getLocalitySlug()).isEqualTo("bengaluru-koramangala");
        assertThat(doc.getLocalityUrlSlug()).isEqualTo("koramangala");
        assertThat(doc.getSellerType()).isEqualTo("AGENT");
        assertThat(doc.getAddressVisibility()).isEqualTo("PUBLIC");
        assertThat(doc.getConquestOptOut()).isTrue();
        assertThat(doc.getOwnerId()).isEqualTo(s.ownerId().toString());
    }

    @Test
    void aSnapshotFromBeforeTheNewFieldsGetsDerivedPlaceSlugsAndNoRef() {
        ListingSnapshot s = snapshot("Bengaluru", "bengaluru-hsr-layout", null, null, null, null, null, null, false);

        PropertyDocument doc = mapper.toDocument(s);

        assertThat(doc.getRef()).isNull();
        assertThat(doc.getSellerType()).isNull();
        assertThat(doc.getAddressVisibility()).isNull();
        assertThat(doc.getConquestOptOut()).isFalse();
        assertThat(doc.getCitySlug()).isEqualTo("bengaluru");
        assertThat(doc.getLocalityUrlSlug()).isEqualTo("hsr-layout");
        // Same rule as listing-service (commons Slugs), so the URL agrees once the ref arrives.
        assertThat(doc.getSlug()).isEqualTo("2-bhk-apartment-for-rent-in-hsr-layout-bengaluru");
    }

    @Test
    void aLocalitySlugWithoutTheCityPrefixIsKeptWhole() {
        PropertyDocument doc = mapper.toDocument(
                snapshot("Pune", "baner", null, null, null, null, null, null, false));

        assertThat(doc.getCitySlug()).isEqualTo("pune");
        assertThat(doc.getLocalityUrlSlug()).isEqualTo("baner");
    }

    @Test
    void noLocalityMeansNoLocalitySlugs() {
        PropertyDocument doc = mapper.toDocument(
                snapshot("Pune", null, null, null, null, null, null, null, false));

        assertThat(doc.getLocalitySlug()).isNull();
        assertThat(doc.getLocalityUrlSlug()).isNull();
        assertThat(doc.getSlug()).isEqualTo("2-bhk-apartment-for-rent-in-pune");
    }

    @Test
    void theDirectoryGivesEverySpellingOfACityOneCanonicalName() {
        places.replace(new PlacesClient.Directory(3,
                List.of(new PlacesClient.City("bengaluru", "Bengaluru", "Karnataka", true)), List.of()));

        for (String spelling : List.of("bengaluru", "BENGALURU", "Bengaluru")) {
            PropertyDocument doc = mapper.toDocument(
                    snapshot(spelling, null, null, null, null, null, null, null, false));
            assertThat(doc.getCity()).as(spelling).isEqualTo("Bengaluru");
            assertThat(doc.getCitySlug()).as(spelling).isEqualTo("bengaluru");
        }
    }

    @Test
    void aPrivateAddressStaysPrivateOnTheCard() {
        ListingSnapshot s = snapshot("Bengaluru", null, "k7m2x9qa", null, "bengaluru", null, SellerType.OWNER,
                AddressVisibility.PRIVATE, false);

        PropertySummary card = PropertySummaryMapper.toSummary(mapper.toDocument(s));

        assertThat(card.latitude()).isEqualTo(12.94);
        assertThat(card.longitude()).isEqualTo(77.62);
    }

    @Test
    void aPublicAddressIsShownToThreePlacesAndPricesArePlainNumbers() {
        ListingSnapshot s = snapshot("Bengaluru", null, "k7m2x9qa", null, "bengaluru", null, SellerType.OWNER,
                AddressVisibility.PUBLIC, false);

        PropertySummary card = PropertySummaryMapper.toSummary(mapper.toDocument(s));

        assertThat(card.latitude()).isEqualTo(12.935);
        assertThat(card.longitude()).isEqualTo(77.625);
        assertThat(card.price().toString()).isEqualTo("15400000");
        assertThat(card.pricePerSqft().toString()).isEqualTo("11719.94");
        assertThat(card.ref()).isEqualTo("k7m2x9qa");
        assertThat(card.sellerType()).isEqualTo("OWNER");
        assertThat(card.carpetAreaSqft()).isEqualTo(1314);
    }

    @Test
    void plainNeverUsesAnExponent() {
        assertThat(PropertySummaryMapper.plain(new BigDecimal("1.54E+7")).toPlainString()).isEqualTo("15400000");
        assertThat(PropertySummaryMapper.plain(new BigDecimal("1.54E+7")).toString()).isEqualTo("15400000");
        assertThat(PropertySummaryMapper.plain(new BigDecimal("63500.00")).toString()).isEqualTo("63500");
        assertThat(PropertySummaryMapper.plain(new BigDecimal("44.40")).toString()).isEqualTo("44.4");
        assertThat(PropertySummaryMapper.plain(null)).isNull();
    }

    static ListingSnapshot snapshot(String city, String localitySlug, String ref, String slug, String citySlug,
            String localityUrlSlug, SellerType sellerType, AddressVisibility visibility, boolean conquestOptOut) {
        Instant now = Instant.parse("2026-12-16T14:06:43Z");
        return new ListingSnapshot(UUID.randomUUID(), 1, UUID.randomUUID(), PropertyStatus.ACTIVE,
                "Sunlit 2 BHK", "Near the metro", ListingType.RENT, PropertyType.APARTMENT, null, null, null, null,
                List.of(), (short) 2, (short) 2, (short) 1, (short) 1, (short) 4, (short) 5, 1314, 1500,
                new BigDecimal("1.54E+7"), new BigDecimal("11719.940"), BigDecimal.ZERO, null, null, false,
                localitySlug == null ? null : UUID.randomUUID(), localitySlug, localitySlug == null ? null : "Koramangala",
                city, "Karnataka", "560034", "12 Main Road", 12.93512, 77.62488, null, false, 0L, 3,
                "https://img.example/1.jpg", 70, null, now, now.plus(Duration.ofDays(60)), now, now,
                ref, slug, citySlug, localityUrlSlug, sellerType, visibility, ContactPreference.PHONE_AND_ENQUIRY,
                conquestOptOut);
    }
}
