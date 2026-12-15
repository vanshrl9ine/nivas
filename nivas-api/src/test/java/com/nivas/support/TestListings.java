package com.nivas.support;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.nivas.auth.UserRepository;
import com.nivas.contracts.identity.Role;
import com.nivas.auth.domain.User;
import com.nivas.catalog.LocalityRepository;
import com.nivas.catalog.PropertyService;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.TenantPreference;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.catalog.domain.Locality;
import com.nivas.contracts.listing.PropertyStatus;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.catalog.dto.PropertyDtos.ImagePayload;
import com.nivas.catalog.dto.PropertyDtos.PropertyDetailResponse;
import com.nivas.catalog.dto.PropertyDtos.UpsertPropertyRequest;
import com.nivas.security.AppUserPrincipal;

/**
 * Sellers and listings for tests that are about something else.
 *
 * <p>A listing needs twenty-odd fields before it is valid, and a test about
 * double-booking a home page slot should not have to care about any of them.
 */
@Component
public class TestListings {

    private final PropertyService propertyService;
    private final UserRepository userRepository;
    private final LocalityRepository localityRepository;

    public TestListings(PropertyService propertyService, UserRepository userRepository,
            LocalityRepository localityRepository) {
        this.propertyService = propertyService;
        this.userRepository = userRepository;
        this.localityRepository = localityRepository;
    }

    /** A brand-new seller, so quota and analytics start from a known zero. */
    public AppUserPrincipal newSeller() {
        User user = userRepository.save(new User(
                "seller-" + UUID.randomUUID() + "@nivas.test", "hash", "Test Seller", null, Role.OWNER));
        return AppUserPrincipal.from(user);
    }

    public PropertyDetailResponse draft(AppUserPrincipal owner, String title, BigDecimal price) {
        return propertyService.create(request(title, price), owner);
    }

    /** Creates and takes a listing live, through the real status transitions. */
    public PropertyDetailResponse published(AppUserPrincipal owner, String title, BigDecimal price) {
        PropertyDetailResponse created = draft(owner, title, price);
        return publish(created.id(), owner);
    }

    public PropertyDetailResponse publish(UUID propertyId, AppUserPrincipal owner) {
        propertyService.changeStatus(propertyId, PropertyStatus.PENDING_REVIEW, owner);
        return propertyService.changeStatus(propertyId, PropertyStatus.ACTIVE, owner);
    }

    public UpsertPropertyRequest request(String title, BigDecimal price) {
        Locality koramangala = localityRepository.findBySlug("bengaluru-koramangala").orElseThrow(
                () -> new IllegalStateException("V2 seed migration did not run"));

        return new UpsertPropertyRequest(
                title,
                "A well-kept home close to shops, transport and parks.",
                ListingType.RENT,
                PropertyType.APARTMENT,
                price,
                new BigDecimal("2500"),
                price.multiply(BigDecimal.valueOf(2)),
                true,
                null,
                (short) 2, (short) 2, (short) 1,
                Furnishing.SEMI_FURNISHED,
                1100, 1350,
                (short) 4, (short) 10, (short) 6,
                koramangala.getId(),
                "80 Feet Road",
                "Bengaluru",
                "Karnataka",
                "560095",
                12.9352,
                77.6245,
                null,
                PossessionStatus.READY_TO_MOVE, TenantPreference.ANY, Facing.EAST,
                Set.of(Amenity.PARKING, Amenity.LIFT),
                List.of(new ImagePayload("https://cdn.nivas.test/1.jpg", "Living room", 1600, 900)));
    }
}
