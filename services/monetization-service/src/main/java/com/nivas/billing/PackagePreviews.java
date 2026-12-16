package com.nivas.billing;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.dto.BillingDtos.PackageResponse;
import com.nivas.billing.dto.BillingDtos.PreviewSurface;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.placement.PlacementService;
import com.nivas.placement.domain.Surface;

/**
 * The pricing page for one listing (§3.14, F-09, BE2-20): for each placement
 * package, whether this listing can be promoted with it and, per surface,
 * where it would appear and how many slots are free in its scope for the
 * package's dates. The scope is the listing's own (as at checkout, DEC-61).
 *
 * <p>Read from the replica only; a listing the replica does not know (or that
 * is someone else's) is {@code not_your_listing}, without saying which.
 */
@Component
public class PackagePreviews {

    public static final String NOT_YOUR_LISTING = "not_your_listing";
    public static final String LISTING_NOT_ACTIVE = "listing_not_active";
    public static final String SOLD_OUT = "sold_out";

    private final ListingRefRepository listings;
    private final PlacementService placements;

    public PackagePreviews(ListingRefRepository listings, PlacementService placements) {
        this.listings = listings;
        this.placements = placements;
    }

    public List<PackageResponse> forListing(List<SalesPackage> packages, UUID listingId, UUID userId,
            LocalDate from) {
        Optional<ListingRef> listing = listings.findById(listingId)
                .filter(ref -> userId != null && userId.equals(ref.getOwnerId()));
        return packages.stream().map(p -> preview(p, listing, from)).toList();
    }

    private PackageResponse preview(SalesPackage salesPackage, Optional<ListingRef> listing, LocalDate from) {
        Map<Surface, Short> slots = salesPackage.getSlotsPerSurface();
        if (slots.isEmpty()) {
            // A listing pack promotes nothing; the listing does not matter.
            return PackageResponse.from(salesPackage, null);
        }
        if (listing.isEmpty()) {
            return PackageResponse.from(salesPackage, null, false, NOT_YOUR_LISTING, null);
        }
        ListingRef ref = listing.get();
        LocalDate to = from.plusDays(salesPackage.getDurationDays());
        Map<String, Integer> free = new java.util.LinkedHashMap<>();
        List<PreviewSurface> preview = new ArrayList<>();
        boolean soldOut = false;
        for (Map.Entry<Surface, Short> entry : slots.entrySet()) {
            Surface surface = entry.getKey();
            String scope = switch (surface.getScopeType()) {
                case NONE -> null;
                case CITY -> ref.getCitySlug();
                case LOCALITY -> ref.getLocalitySlug();
            };
            if (surface.isScoped() && (scope == null || scope.isBlank())) {
                // A locality package for a listing with no locality cannot be booked.
                soldOut = true;
                continue;
            }
            PlacementService.Availability availability = placements.availability(surface, scope, from, to);
            free.put(surface.name(), availability.freeCount());
            if (availability.freeCount() < entry.getValue()) {
                soldOut = true;
            }
            String scopeName = scopeName(surface, ref, availability.scope());
            preview.add(new PreviewSurface(surface.name(), availability.scope(), scopeName, availability.capacity(),
                    availability.freeCount(), text(surface, ref, scopeName, availability)));
        }
        String reason = !ref.isActive() ? LISTING_NOT_ACTIVE : soldOut ? SOLD_OUT : null;
        return PackageResponse.from(salesPackage, free, reason == null, reason, preview);
    }

    private static String scopeName(Surface surface, ListingRef ref, String scopeKey) {
        return switch (surface.getScopeType()) {
            case NONE -> "All India";
            case CITY -> ref.getCity() != null ? ref.getCity() : scopeKey;
            case LOCALITY -> ref.getLocalityName() == null ? scopeKey
                    : ref.getCity() == null ? ref.getLocalityName() : ref.getLocalityName() + ", " + ref.getCity();
        };
    }

    /**
     * "Your 2 BHK in Koramangala will appear at the top of rent searches in
     * Bengaluru that match it. 2 of 3 free in Bengaluru."
     */
    static String text(Surface surface, ListingRef ref, String scopeName, PlacementService.Availability availability) {
        String home = home(ref);
        String place = ref.getLocalityName() != null ? ref.getLocalityName() : ref.getCity();
        String subject = "Your " + home + (place == null ? "" : " in " + place);
        String searches = "SALE".equals(ref.getListingType()) ? "buy" : "RENT".equals(ref.getListingType()) ? "rent"
                : "matching";
        String city = ref.getCity() == null ? scopeName : ref.getCity();
        String where = switch (surface) {
            case SEARCH_TOP -> "will appear at the top of " + searches + " searches in " + city + " that match it";
            case SEARCH_SIDEBAR -> "will appear beside " + searches + " search results in " + city
                    + " that match it";
            case LOCALITY_TOP -> "will appear at the top of " + searches + " searches in " + scopeName
                    + " that match it";
            case CITY_HOME_HERO -> "will be the banner on the " + city + " home page";
            case CITY_HOME_FEATURED -> "will be among the featured homes on the " + city + " home page";
            case SIMILAR_RAIL -> "will appear among similar homes on other listings in " + city;
            case NATIONAL_HOME_HERO -> "will appear on the all-India home page";
            case ALERT_EMAIL -> "will appear in saved-search alert emails that match it";
        };
        return subject + " " + where + ". " + availability.freeCount() + " of " + availability.capacity()
                + " free in " + scopeName + ".";
    }

    /** "2 BHK", "office", or "home" when the replica does not know yet. */
    private static String home(ListingRef ref) {
        if (ref.getBedrooms() != null && ref.getBedrooms() > 0) {
            return ref.getBedrooms() + " BHK";
        }
        if (ref.getPropertyType() != null) {
            return ref.getPropertyType().replace('_', ' ').toLowerCase(Locale.ROOT);
        }
        return "home";
    }
}
