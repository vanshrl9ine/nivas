package com.nivas.indexing;

import java.util.ArrayList;
import java.util.List;

import org.springframework.data.elasticsearch.core.geo.GeoPoint;
import org.springframework.data.elasticsearch.core.suggest.Completion;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.ListingSnapshot;
import com.nivas.contracts.listing.Amenity;
import com.nivas.search.document.PropertyDocument;

/**
 * Projects a listing snapshot into the flat search document.
 *
 * <p>Denormalisation happens on purpose: locality name, cover image and
 * price-per-sqft are all derivable, but computing them at query time would mean
 * either a join Elasticsearch cannot do or a script that runs per hit.
 *
 * <p>Since the split, every input comes from the {@link ListingSnapshot} event.
 * The derived values that need listing-service's own data (price drop from the
 * price history, cover image) arrive precomputed; this class no longer reads a
 * database, which is what lets search run without one.
 */
@Component
public class PropertyDocumentMapper {

    public PropertyDocument toDocument(ListingSnapshot s) {
        PropertyDocument doc = new PropertyDocument();

        doc.setId(s.id().toString());
        // Elasticsearch's external versioning treats 0 as "unversioned", so the
        // JPA version (which starts at 0) is shifted by one. Only the ordering
        // matters, and this keeps it strictly positive.
        doc.setVersion(s.version() + 1);

        doc.setOwnerId(s.ownerId().toString());
        doc.setTitle(s.title());
        doc.setDescription(s.description());

        doc.setListingType(s.listingType().name());
        doc.setPossessionStatus(s.possessionStatus() == null ? null : s.possessionStatus().name());
        doc.setTenantPreference(s.tenantPreference() == null ? null : s.tenantPreference().name());
        doc.setFacing(s.facing() == null ? null : s.facing().name());
        doc.setReraApproved(s.reraId() != null && !s.reraId().isBlank());
        doc.setPropertyType(s.propertyType().name());
        doc.setStatus(s.status().name());
        doc.setFurnishing(s.furnishing() == null ? null : s.furnishing().name());
        doc.setAmenities(s.amenities() == null ? List.of()
                : s.amenities().stream().map(Amenity::name).sorted().toList());

        doc.setBedrooms(s.bedrooms());
        doc.setBathrooms(s.bathrooms());
        doc.setBalconies(s.balconies());
        doc.setFloorNumber(s.floorNumber());
        doc.setTotalFloors(s.totalFloors());
        // Both fields required: an unknown floor is not the same as "not top".
        doc.setTopFloor(s.floorNumber() == null || s.totalFloors() == null
                ? null
                : s.floorNumber().equals(s.totalFloors()));
        doc.setAgeYears(s.ageYears());
        doc.setCarpetAreaSqft(s.carpetAreaSqft());
        doc.setBuiltUpAreaSqft(s.builtUpAreaSqft());

        doc.setPrice(s.price());
        doc.setPricePerSqft(s.pricePerSqft());
        doc.setPriceDropPercent(s.priceDropPercent() == null ? java.math.BigDecimal.ZERO : s.priceDropPercent());
        doc.setMaintenanceMonthly(s.maintenanceMonthly());
        doc.setPriceNegotiable(s.priceNegotiable());

        if (s.localityId() != null) {
            doc.setLocalityId(s.localityId().toString());
            doc.setLocalitySlug(s.localitySlug());
            doc.setLocalityName(s.localityName());
        }

        // Stored as the seller wrote it: results and cards show it. Filters,
        // facets and the suggester's city context still see it lowercased,
        // because the mapping's keyword normaliser applies to the indexed term.
        doc.setCity(s.city());
        doc.setState(s.state());
        doc.setPincode(s.pincode());
        doc.setAddressLine(s.addressLine());

        if (s.latitude() != null && s.longitude() != null) {
            doc.setLocation(new GeoPoint(s.latitude(), s.longitude()));
        }

        doc.setVerified(s.verified());
        doc.setViewCount(s.viewCount());
        doc.setImageCount(s.imageCount());
        doc.setCoverImageUrl(s.coverImageUrl());

        doc.setAvailableFrom(s.availableFrom());
        doc.setPublishedAt(s.publishedAt());
        doc.setUpdatedAt(s.updatedAt());

        doc.setSuggest(buildSuggest(s));
        return doc;
    }

    /**
     * Feeds the type-ahead. Several phrasings are indexed for the same listing so
     * "2 bhk koramangala", "koramangala apartment" and the raw title all lead to
     * it — users do not type titles, they type intent.
     */
    private Completion buildSuggest(ListingSnapshot s) {
        List<String> inputs = new ArrayList<>(8);
        inputs.add(s.title());

        String area = s.localityName() != null ? s.localityName() : s.city();

        if (area != null) {
            /*
             * Area-leading phrasings matter more than they look.
             *
             * A completion suggester matches a prefix against the START of each
             * input, not anywhere inside it. Indexing only "Bright 2 BHK ... in
             * Koramangala" means someone typing "kora" — which is what people
             * actually type — matches nothing at all. So the area leads its own
             * inputs.
             */
            inputs.add(area);
            if (s.bedrooms() != null) {
                inputs.add(area + " " + s.bedrooms() + " BHK");
                inputs.add(s.bedrooms() + " BHK in " + area);
            }
            inputs.add(area + " " + humanise(s.propertyType().name()).toLowerCase());
            inputs.add(humanise(s.propertyType().name()) + " in " + area);
        }

        if (s.city() != null && !s.city().equalsIgnoreCase(area)) {
            inputs.add(s.city());
        }

        Completion completion = new Completion(inputs.stream()
                .filter(input -> input != null && !input.isBlank())
                .distinct()
                .toList());

        // Verified listings surface first in the dropdown, mirroring the ranking
        // rule in the main query so suggestions do not contradict results.
        completion.setWeight(s.verified() ? 10 : 1);
        return completion;
    }

    private static String humanise(String value) {
        String spaced = value.replace('_', ' ').toLowerCase();
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }
}
