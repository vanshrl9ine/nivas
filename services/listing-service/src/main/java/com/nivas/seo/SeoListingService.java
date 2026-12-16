package com.nivas.seo;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.ListingNotFoundException;
import com.nivas.catalog.ListingRefs;
import com.nivas.catalog.ListingSlugs;
import com.nivas.catalog.PropertyRepository;
import com.nivas.catalog.PublicLocation;
import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;
import com.nivas.contracts.listing.ContactPreference;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.place.PlaceDirectory;
import com.nivas.place.PlaceProblems.InvalidParameter;
import com.nivas.seller.SellerProfile;
import com.nivas.seller.SellerProfileRepository;
import com.nivas.seller.SellerSummary;

/**
 * Reads for the web's server-rendered listing pages. Side-effect free: no view
 * is recorded, nothing is cached in Redis (the CDN does that, validated by the
 * ETag).
 */
@Service
public class SeoListingService {

    /** Off the market: a page that existed answers 410, so search engines drop it quickly. */
    static final Set<PropertyStatus> GONE = EnumSet.of(PropertyStatus.SOLD, PropertyStatus.RENTED,
            PropertyStatus.ARCHIVED, PropertyStatus.EXPIRED);

    /** What one lookup found: a live or a gone listing (nothing public is an exception). */
    sealed interface Outcome {
        Property property();

        ListingSlugs.Identity identity();
    }

    record Live(Property property, ListingSlugs.Identity identity) implements Outcome {
    }

    record Gone(Property property, ListingSlugs.Identity identity) implements Outcome {
    }

    /** A listing page as the controller answers it. */
    public sealed interface Page {
    }

    /** @param version the row version, for the ETag */
    /**
     * @param etag weak validator over everything the body is built from: the
     *             listing row, the places registry (city and locality names and
     *             URL slugs) and the seller replica (name, badges, agency), so a
     *             renamed locality or a seller verifying their phone is a new
     *             representation too (B1-W1-5)
     */
    public record LivePage(SeoListingResponse body, String etag, java.time.Instant updatedAt) implements Page {
    }

    public record GonePage(SeoListingResponse.Gone body) implements Page {
    }

    private final PropertyRepository properties;
    private final SellerProfileRepository sellers;
    private final PlaceDirectory places;
    private final com.nivas.media.MediaProperties media;

    public SeoListingService(PropertyRepository properties, SellerProfileRepository sellers, PlaceDirectory places,
            com.nivas.media.MediaProperties media) {
        this.properties = properties;
        this.sellers = sellers;
        this.places = places;
        this.media = media;
    }

    @Transactional(readOnly = true)
    public Page page(String ref) {
        Outcome outcome = byRef(ref);
        if (outcome instanceof Gone gone) {
            return new GonePage(gone(gone));
        }
        Property property = outcome.property();
        long placesVersion = places.version();
        long sellerVersion = sellers.findById(property.getOwnerId()).map(SellerProfile::getSourceVersion).orElse(0L);
        String etag = "W/\"" + property.getPublicRef() + "-v" + property.getVersion() + "-p" + placesVersion + "-s"
                + sellerVersion + "\"";
        return new LivePage(toResponse((Live) outcome), etag, property.getUpdatedAt());
    }

    @Transactional(readOnly = true)
    public SeoListingResponse.Resolved resolve(String ref, UUID id) {
        if (ref != null && !ref.isBlank()) {
            return resolved(byRef(ref));
        }
        if (id == null) {
            throw new InvalidParameter("ref or id is required");
        }
        return resolved(classify(properties.findByIdWithDetail(id), "No listing with id " + id));
    }

    private Outcome byRef(String ref) {
        if (!ListingRefs.isRef(ref)) {
            throw new InvalidParameter("Not a listing ref");
        }
        return classify(properties.findByPublicRef(ref), "No listing with ref " + ref);
    }

    SeoListingResponse toResponse(Live live) {
        Property p = live.property();
        ListingSlugs.Identity identity = live.identity();
        PlaceDirectory.City city = places.findActiveCity(p.getCity()).orElse(null);
        PlaceDirectory.Locality locality = p.getLocality() == null ? null
                : places.locality(p.getLocality().getId()).orElse(null);
        PublicLocation location = PublicLocation.of(p);
        List<SeoListingResponse.Image> images = p.getImages().stream()
                .map(this::image)
                .toList();
        return new SeoListingResponse(p.getId(), identity.ref(), identity.slug(), p.getStatus(),
                p.getListingType(), p.getPropertyType(), p.getTitle(), p.getDescription(),
                p.getPrice(), p.pricePerSqft(), p.getMaintenanceMonthly(), p.getSecurityDeposit(),
                p.isPriceNegotiable(), p.getAvailableFrom(),
                p.getBedrooms(), p.getBathrooms(), p.getBalconies(), p.getFurnishing(),
                p.getCarpetAreaSqft(), p.getBuiltUpAreaSqft(), p.getFloorNumber(), p.getTotalFloors(),
                p.getAgeYears(), p.getFacing(), p.getPossessionStatus(), p.getTenantPreference(), p.getReraId(),
                city == null
                        ? new SeoListingResponse.City(identity.citySlug(), p.getCity(), p.getState())
                        : new SeoListingResponse.City(city.slug(), city.name(), city.state()),
                locality == null || identity.localityUrlSlug() == null ? null
                        : new SeoListingResponse.Locality(locality.slug(), locality.urlSlug(), locality.name()),
                location.addressVisibility(), location.addressLine(), p.getPincode(),
                location.latitude(), location.longitude(),
                p.getAmenities().stream().sorted().toList(),
                images,
                SellerSummary.of(sellers.findById(p.getOwnerId()).orElse(null)),
                // Stored from BE1-22; until then every listing takes phone calls and enquiries.
                ContactPreference.PHONE_AND_ENQUIRY,
                p.getPublishedAt(), p.getUpdatedAt(), p.getExpiresAt());
    }

    static SeoListingResponse.Gone gone(Gone gone) {
        Property p = gone.property();
        ListingSlugs.Identity identity = gone.identity();
        return new SeoListingResponse.Gone("listing_gone", identity.ref(), identity.slug(), p.getStatus(),
                p.getClosedAt(), identity.citySlug(), identity.localityUrlSlug(), p.getListingType(),
                p.getPropertyType(), p.getBedrooms());
    }

    static SeoListingResponse.Resolved resolved(Outcome outcome) {
        Property p = outcome.property();
        ListingSlugs.Identity identity = outcome.identity();
        boolean gone = outcome instanceof Gone;
        return new SeoListingResponse.Resolved(gone ? "GONE" : "LIVE", p.getId(), identity.ref(), identity.slug(),
                identity.citySlug(), identity.localityUrlSlug(), p.getListingType(), p.getPropertyType(),
                p.getBedrooms(), gone ? p.getStatus() : null, gone ? p.getClosedAt() : null);
    }

    private Outcome classify(Optional<Property> found, String notFound) {
        Property property = found.orElseThrow(() -> new ListingNotFoundException(notFound));
        ListingSlugs.Identity identity = ListingSlugs.identity(property, places);
        if (property.getStatus() == PropertyStatus.ACTIVE) {
            return new Live(property, identity);
        }
        // Drafts, listings in review (including ones hidden by reports) and
        // listings closed before they were ever published never had a page.
        if (GONE.contains(property.getStatus()) && property.getPublishedAt() != null) {
            return new Gone(property, identity);
        }
        throw new ListingNotFoundException(notFound);
    }

    private SeoListingResponse.Image image(PropertyImage image) {
        // A 1200x630 share image exists only for uploaded photos (BE1-14), not pasted links.
        String og = image.getMediaId() == null ? null
                : media.publicUrl(com.nivas.media.MediaUpload.publicKey(image.getMediaId(), "og.jpg"));
        return new SeoListingResponse.Image(image.getUrl(), image.getCaption(), image.getWidth(),
                image.getHeight(), image.getPosition(), og);
    }
}
