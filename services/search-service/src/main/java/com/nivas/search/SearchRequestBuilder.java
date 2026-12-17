package com.nivas.search;

import java.math.BigDecimal;
import java.util.List;

import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.search.dto.SearchDtos.SortOption;

/**
 * Builder for {@link SearchRequest}.
 *
 * <p>The record has forty-odd components, nearly all nullable. Constructing it
 * positionally is unreadable and, worse, silently wrong the moment a component
 * is inserted — every argument shifts one place and it still compiles. Naming
 * the fields means a caller states only what it means.
 *
 * <p>Started as a test helper and moved into main when the natural-language
 * assistant needed to build requests a field at a time. That is the honest place
 * for it: anything that assembles a request from parts wants this, and two
 * copies would drift.
 */
public final class SearchRequestBuilder {

    private String q;
    private String city;
    private List<String> localitySlugs;
    private ListingType listingType;
    private List<PropertyType> propertyTypes;
    private BigDecimal minPrice;
    private BigDecimal maxPrice;
    private List<Short> bedrooms;
    private Integer minAreaSqft;
    private Integer maxAreaSqft;
    private List<Furnishing> furnishing;
    private List<Amenity> amenities;
    private Boolean verifiedOnly;
    private com.nivas.contracts.listing.SellerType sellerType;
    private java.time.Instant publishedAfter;
    private Double lat;
    private Double lon;
    private Double radiusKm;
    private Double topLeftLat;
    private Double topLeftLon;
    private Double bottomRightLat;
    private Double bottomRightLon;
    private String polygon;
    private SortOption sort;

    private Short minBathrooms;
    private Short minBalconies;
    private Short maxAgeYears;
    private java.math.BigDecimal maxPricePerSqft;
    private java.math.BigDecimal maxMaintenanceMonthly;
    private Boolean priceNegotiableOnly;
    private Boolean notGroundFloor;
    private Boolean notTopFloor;
    private Short minFloor;
    private Short maxFloor;
    private Integer minImageCount;
    private Integer newInLastDays;
    private java.time.LocalDate availableBy;
    private List<com.nivas.contracts.listing.PossessionStatus> possessionStatuses;
    private com.nivas.contracts.listing.TenantPreference tenantPreference;
    private List<com.nivas.contracts.listing.Facing> facings;
    private Boolean reraApprovedOnly;
    private Boolean priceReducedOnly;
    private Integer page;
    private Integer size;

    public static SearchRequestBuilder request() {
        return new SearchRequestBuilder();
    }

    public SearchRequestBuilder q(String value) {
        this.q = value;
        return this;
    }

    public SearchRequestBuilder city(String value) {
        this.city = value;
        return this;
    }

    public SearchRequestBuilder listingType(ListingType value) {
        this.listingType = value;
        return this;
    }

    public SearchRequestBuilder propertyTypes(PropertyType... values) {
        this.propertyTypes = List.of(values);
        return this;
    }

    public SearchRequestBuilder price(String min, String max) {
        this.minPrice = min == null ? null : new BigDecimal(min);
        this.maxPrice = max == null ? null : new BigDecimal(max);
        return this;
    }

    public SearchRequestBuilder bedrooms(Short... values) {
        this.bedrooms = List.of(values);
        return this;
    }

    public SearchRequestBuilder amenities(Amenity... values) {
        this.amenities = List.of(values);
        return this;
    }

    public SearchRequestBuilder verifiedOnly(boolean value) {
        this.verifiedOnly = value;
        return this;
    }

    public SearchRequestBuilder publishedAfter(java.time.Instant value) {
        this.publishedAfter = value;
        return this;
    }

    public SearchRequestBuilder point(double lat, double lon, double radiusKm) {
        this.lat = lat;
        this.lon = lon;
        this.radiusKm = radiusKm;
        return this;
    }

    public SearchRequestBuilder boundingBox(double topLeftLat, double topLeftLon,
            double bottomRightLat, double bottomRightLon) {
        this.topLeftLat = topLeftLat;
        this.topLeftLon = topLeftLon;
        this.bottomRightLat = bottomRightLat;
        this.bottomRightLon = bottomRightLon;
        return this;
    }

    public SearchRequestBuilder sort(SortOption value) {
        this.sort = value;
        return this;
    }

    public SearchRequestBuilder minBathrooms(int value) {
        this.minBathrooms = (short) value;
        return this;
    }

    public SearchRequestBuilder maxAgeYears(int value) {
        this.maxAgeYears = (short) value;
        return this;
    }

    public SearchRequestBuilder maxPricePerSqft(String value) {
        this.maxPricePerSqft = new java.math.BigDecimal(value);
        return this;
    }

    public SearchRequestBuilder notGroundFloor() {
        this.notGroundFloor = true;
        return this;
    }

    public SearchRequestBuilder notTopFloor() {
        this.notTopFloor = true;
        return this;
    }

    public SearchRequestBuilder minImageCount(int value) {
        this.minImageCount = value;
        return this;
    }

    public SearchRequestBuilder newInLastDays(int value) {
        this.newInLastDays = value;
        return this;
    }

    public SearchRequestBuilder availableBy(java.time.LocalDate value) {
        this.availableBy = value;
        return this;
    }

    public SearchRequestBuilder possessionStatuses(com.nivas.contracts.listing.PossessionStatus... values) {
        this.possessionStatuses = List.of(values);
        return this;
    }

    public SearchRequestBuilder tenantPreference(com.nivas.contracts.listing.TenantPreference value) {
        this.tenantPreference = value;
        return this;
    }

    public SearchRequestBuilder priceReducedOnly() {
        this.priceReducedOnly = true;
        return this;
    }

    /** A drawn area, "lat,lon;lat,lon;…" (BE2-27). */
    public SearchRequestBuilder polygon(String value) {
        this.polygon = value;
        return this;
    }

    public SearchRequest build() {
        return new SearchRequest(q, city, localitySlugs, listingType, propertyTypes,
                minPrice, maxPrice, bedrooms, minAreaSqft, maxAreaSqft,
                minBathrooms, minBalconies, maxAgeYears, maxPricePerSqft,
                maxMaintenanceMonthly, priceNegotiableOnly,
                notGroundFloor, notTopFloor, minFloor, maxFloor,
                minImageCount, newInLastDays, availableBy,
                possessionStatuses, tenantPreference, facings,
                reraApprovedOnly, priceReducedOnly,
                furnishing, amenities,
                verifiedOnly, sellerType, publishedAfter, lat, lon, radiusKm,
                topLeftLat, topLeftLon, bottomRightLat, bottomRightLon, polygon,
                sort, page, size);
    }

    /**
     * Seeds the builder from an existing request.
     *
     * <p>What makes conversational refinement work: "actually make it three
     * bedrooms" has to keep the city, the budget and everything else the user
     * already said.
     */
    public static SearchRequestBuilder from(SearchRequest existing) {
        SearchRequestBuilder b = new SearchRequestBuilder();
        if (existing == null) {
            return b;
        }
        b.q = existing.q();
        b.city = existing.city();
        b.localitySlugs = existing.localitySlugs();
        b.listingType = existing.listingType();
        b.propertyTypes = existing.propertyTypes();
        b.minPrice = existing.minPrice();
        b.maxPrice = existing.maxPrice();
        b.bedrooms = existing.bedrooms();
        b.minAreaSqft = existing.minAreaSqft();
        b.maxAreaSqft = existing.maxAreaSqft();
        b.minBathrooms = existing.minBathrooms();
        b.minBalconies = existing.minBalconies();
        b.maxAgeYears = existing.maxAgeYears();
        b.maxPricePerSqft = existing.maxPricePerSqft();
        b.maxMaintenanceMonthly = existing.maxMaintenanceMonthly();
        b.priceNegotiableOnly = existing.priceNegotiableOnly();
        b.notGroundFloor = existing.notGroundFloor();
        b.notTopFloor = existing.notTopFloor();
        b.minFloor = existing.minFloor();
        b.maxFloor = existing.maxFloor();
        b.minImageCount = existing.minImageCount();
        b.newInLastDays = existing.newInLastDays();
        b.availableBy = existing.availableBy();
        b.possessionStatuses = existing.possessionStatuses();
        b.tenantPreference = existing.tenantPreference();
        b.facings = existing.facings();
        b.reraApprovedOnly = existing.reraApprovedOnly();
        b.priceReducedOnly = existing.priceReducedOnly();
        b.furnishing = existing.furnishing();
        b.amenities = existing.amenities();
        b.verifiedOnly = existing.verifiedOnly();
        b.sellerType = existing.sellerType();
        b.publishedAfter = existing.publishedAfter();
        b.lat = existing.lat();
        b.lon = existing.lon();
        b.radiusKm = existing.radiusKm();
        b.topLeftLat = existing.topLeftLat();
        b.topLeftLon = existing.topLeftLon();
        b.bottomRightLat = existing.bottomRightLat();
        b.bottomRightLon = existing.bottomRightLon();
        b.polygon = existing.polygon();
        b.sort = existing.sort();
        b.page = existing.page();
        b.size = existing.size();
        return b;
    }

    public SearchRequestBuilder text(String value) {
        this.q = value;
        return this;
    }

    public SearchRequestBuilder localitySlugs(List<String> values) {
        this.localitySlugs = values;
        return this;
    }

    public SearchRequestBuilder propertyTypes(List<PropertyType> values) {
        this.propertyTypes = values;
        return this;
    }

    public SearchRequestBuilder bedrooms(List<Short> values) {
        this.bedrooms = values;
        return this;
    }

    public SearchRequestBuilder furnishing(List<Furnishing> values) {
        this.furnishing = values;
        return this;
    }

    public SearchRequestBuilder amenities(List<Amenity> values) {
        this.amenities = values;
        return this;
    }

    public SearchRequestBuilder minPrice(BigDecimal value) {
        this.minPrice = value;
        return this;
    }

    public SearchRequestBuilder maxPrice(BigDecimal value) {
        this.maxPrice = value;
        return this;
    }

    public SearchRequestBuilder minAreaSqft(Integer value) {
        this.minAreaSqft = value;
        return this;
    }

    public SearchRequestBuilder possessionStatuses(List<com.nivas.contracts.listing.PossessionStatus> values) {
        this.possessionStatuses = values;
        return this;
    }

    public SearchRequestBuilder facings(List<com.nivas.contracts.listing.Facing> values) {
        this.facings = values;
        return this;
    }

    public SearchRequestBuilder verifiedOnly(Boolean value) {
        this.verifiedOnly = value;
        return this;
    }

    public SearchRequestBuilder reraApprovedOnly(Boolean value) {
        this.reraApprovedOnly = value;
        return this;
    }

    public SearchRequestBuilder priceReducedOnly(Boolean value) {
        this.priceReducedOnly = value;
        return this;
    }

    public SearchRequestBuilder notGroundFloor(Boolean value) {
        this.notGroundFloor = value;
        return this;
    }

    public SearchRequestBuilder sellerType(com.nivas.contracts.listing.SellerType value) {
        this.sellerType = value;
        return this;
    }

    public SearchRequestBuilder localitySlugs(String... values) {
        this.localitySlugs = List.of(values);
        return this;
    }

    public SearchRequestBuilder areaSqft(Integer min, Integer max) {
        this.minAreaSqft = min;
        this.maxAreaSqft = max;
        return this;
    }

    public SearchRequestBuilder paging(Integer page, Integer size) {
        this.page = page;
        this.size = size;
        return this;
    }

}
