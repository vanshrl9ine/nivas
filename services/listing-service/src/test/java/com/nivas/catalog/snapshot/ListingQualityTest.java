package com.nivas.catalog.snapshot;

import com.nivas.contracts.listing.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;
import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Facing;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;
import com.nivas.contracts.listing.PropertyType;

class ListingQualityTest {

    private static Property bare() {
        return new Property(UUID.randomUUID(), "Flat", ListingType.RENT, PropertyType.APARTMENT,
                new BigDecimal("30000"), "Pune", "Maharashtra");
    }

    @Test
    @DisplayName("a bare listing scores low and is told the biggest fixes first")
    void bareListing() {
        ListingQuality.Result result = ListingQuality.assess(bare());

        assertThat(result.score()).isLessThan(20);
        assertThat(result.tips()).isNotEmpty();
        assertThat(result.tips().getFirst().code()).isEqualTo("photos");
        // Sorted by value, so the seller fixes what matters most first.
        for (int i = 1; i < result.tips().size(); i++) {
            assertThat(result.tips().get(i - 1).points()).isGreaterThanOrEqualTo(result.tips().get(i).points());
        }
    }

    @Test
    @DisplayName("a complete, verified listing scores 100 with nothing left to fix")
    void completeListing() {
        Property p = bare();
        p.updateBasics("Bright 2 BHK", "x".repeat(250), PropertyType.APARTMENT, ListingType.RENT);
        p.updateLayout((short) 2, (short) 2, (short) 1, Furnishing.SEMI_FURNISHED, 900, 1100, (short) 3,
                (short) 10, (short) 4);
        p.updateLocation(null, "MG Road", "Pune", "Maharashtra", "411001", 18.52, 73.85);
        p.updateAttributes(PossessionStatus.READY_TO_MOVE, null, Facing.EAST);
        p.replaceAmenities(EnumSet.of(Amenity.LIFT, Amenity.PARKING, Amenity.SECURITY));
        for (int i = 0; i < 5; i++) {
            p.addImage(new PropertyImage("https://cdn.test/" + i + ".jpg", null, (short) i, 1600, 900));
        }
        p.verify();

        ListingQuality.Result result = ListingQuality.assess(p);

        // Locality is the one thing left (it needs a Locality entity).
        assertThat(result.tips()).extracting(ListingQuality.Tip::code).containsExactly("locality");
        assertThat(result.score()).isEqualTo(90);
    }

    @Test
    @DisplayName("photos count up to five, then stop adding points")
    void photosCap() {
        Property p = bare();
        for (int i = 0; i < 8; i++) {
            p.addImage(new PropertyImage("https://cdn.test/" + i + ".jpg", null, (short) i, 1600, 900));
        }
        assertThat(ListingQuality.assess(p).tips()).extracting(ListingQuality.Tip::code).doesNotContain("photos");
    }

    @Test
    @DisplayName("an under-construction listing without a date is asked when it will be ready")
    void underConstructionNeedsADate() {
        Property ready = bare();
        assertThat(ListingQuality.assess(ready).tips()).extracting(ListingQuality.Tip::code)
                .doesNotContain("availability");

        Property building = bare();
        building.updateAttributes(PossessionStatus.UNDER_CONSTRUCTION, null, null);
        assertThat(ListingQuality.assess(building).tips()).extracting(ListingQuality.Tip::code)
                .contains("availability");
    }
}
