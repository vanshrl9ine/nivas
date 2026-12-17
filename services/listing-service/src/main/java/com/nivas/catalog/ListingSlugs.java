package com.nivas.catalog;

import com.nivas.catalog.domain.Property;
import com.nivas.common.Slugs;
import com.nivas.place.PlaceDirectory;

/**
 * A listing's computed URL slug and canonical place slugs (§3.2).
 *
 * <p>The slug is built from structured fields only, never the seller's title:
 * {@code {bhk}-bhk-{type}-for-{rent|sale}-in-{localityUrlSlug}-{citySlug}}.
 * Editing the title or price leaves it alone; changing the locality, BHK, type
 * or listing type changes it. The ref never changes, and it alone identifies
 * the listing, so an old slug still finds the page.
 */
public final class ListingSlugs {

    /** Canonical place slugs of a listing; {@code localityUrlSlug} is null without a locality. */
    public record Place(String citySlug, String localityUrlSlug) {
    }

    /** Everything a payload needs to build the listing's URL. */
    public record Identity(String ref, String slug, String citySlug, String localityUrlSlug) {
    }

    private ListingSlugs() {
    }

    public static String of(Property property, Place place) {
        return Slugs.listingSlug(property.getBedrooms(), property.getPropertyType(), property.getListingType(),
                place.localityUrlSlug(), place.citySlug());
    }

    /**
     * The listing's place as the registry knows it. A city outside the registry
     * (a listing created before cities were validated) falls back to the
     * slugified name, which is what search derives for it too. The locality is
     * used only when it belongs to that city.
     */
    public static Place placeOf(Property property, PlaceDirectory places) {
        return placeOf(property.getCity(), property.getLocality() != null,
                property.getLocality() == null ? null : property.getLocality().getId(), places);
    }

    /** {@link #placeOf(Property, PlaceDirectory)} from the raw columns, for bulk reads. */
    public static Place placeOf(String city, java.util.UUID localityId, PlaceDirectory places) {
        return placeOf(city, localityId != null, localityId, places);
    }

    private static Place placeOf(String city, boolean hasLocality, java.util.UUID localityId,
            PlaceDirectory places) {
        String citySlug = places.findActiveCity(city)
                .map(PlaceDirectory.City::slug)
                .orElseGet(() -> emptyToNull(Slugs.slugify(city)));
        String localityUrlSlug = !hasLocality ? null
                : places.locality(localityId)
                        .filter(locality -> locality.citySlug().equals(citySlug))
                        .map(PlaceDirectory.Locality::urlSlug)
                        .orElse(null);
        return new Place(citySlug, localityUrlSlug);
    }

    public static Identity identity(Property property, PlaceDirectory places) {
        Place place = placeOf(property, places);
        return new Identity(property.getPublicRef(), of(property, place), place.citySlug(),
                place.localityUrlSlug());
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
