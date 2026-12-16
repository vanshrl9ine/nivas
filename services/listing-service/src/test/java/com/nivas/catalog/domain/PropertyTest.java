package com.nivas.catalog.domain;

import com.nivas.contracts.listing.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ValidationException;

class PropertyTest {

    private static final Duration PERIOD = Duration.ofDays(60);

    private static Property draft() {
        return new Property(UUID.randomUUID(), "2 BHK in Koramangala", ListingType.RENT, PropertyType.APARTMENT,
                new BigDecimal("35000.00"), "Bengaluru", "Karnataka");
    }

    private static Property publishable() {
        Property property = draft();
        property.updateLocation(null, "80 Feet Road", "Bengaluru", "Karnataka", "560095", 12.9352, 77.6245);
        property.updateLayout((short) 2, (short) 2, (short) 1, Furnishing.SEMI_FURNISHED,
                1100, 1300, (short) 3, (short) 8, (short) 5);
        property.addImage(new PropertyImage("https://cdn.test/1.jpg", null, (short) 0, 1600, 900));
        property.transitionTo(PropertyStatus.PENDING_REVIEW);
        return property;
    }

    @Test
    @DisplayName("a new listing starts as a draft")
    void startsAsDraft() {
        assertThat(draft().getStatus()).isEqualTo(PropertyStatus.DRAFT);
    }

    @Test
    @DisplayName("publishing requires coordinates")
    void publishRequiresCoordinates() {
        Property property = draft();
        property.addImage(new PropertyImage("https://cdn.test/1.jpg", null, (short) 0, 100, 100));
        property.updateLayout((short) 2, (short) 2, null, null, 1100, null, null, null, null);
        property.transitionTo(PropertyStatus.PENDING_REVIEW);

        assertThatThrownBy(() -> property.publish(PERIOD))
                .isInstanceOf(ValidationException.class)
                .hasMessageContaining("coordinates");
    }

    @Test
    @DisplayName("publishing requires at least one photo")
    void publishRequiresAPhoto() {
        Property property = draft();
        property.updateLocation(null, null, "Bengaluru", "Karnataka", null, 12.9, 77.6);
        property.updateLayout((short) 2, null, null, null, null, null, null, null, null);
        property.transitionTo(PropertyStatus.PENDING_REVIEW);

        assertThatThrownBy(() -> property.publish(PERIOD))
                .isInstanceOf(ValidationException.class)
                .hasMessageContaining("photo");
    }

    @Test
    @DisplayName("PM-7: an incomplete draft cannot be submitted for review, and every missing item is named")
    void submitRequiresCompletenessAndListsEverything() {
        Property property = draft();

        assertThatThrownBy(property::submitForReview)
                .isInstanceOf(ValidationException.class)
                .hasMessage("This listing is not ready to publish yet. It needs coordinates, at least one photo, "
                        + "a bedroom count.")
                .satisfies(ex -> assertThat(((ValidationException) ex).getErrors())
                        .extracting(ApiException.FieldError::field)
                        .containsExactly("latitude", "longitude", "images", "bedrooms"));
        assertThat(property.getStatus()).isEqualTo(PropertyStatus.DRAFT);

        Property complete = publishable();
        assertThat(complete.getStatus()).isEqualTo(PropertyStatus.PENDING_REVIEW);
        Property again = draft();
        again.updateLocation(null, null, "Bengaluru", "Karnataka", null, 12.9, 77.6);
        again.updateLayout((short) 2, null, null, null, null, null, null, null, null);
        again.addImage(new PropertyImage("https://cdn.test/1.jpg", null, (short) 0, 100, 100));
        again.submitForReview();
        assertThat(again.getStatus()).isEqualTo(PropertyStatus.PENDING_REVIEW);
    }

    @Test
    @DisplayName("publishing sets publishedAt and makes the listing searchable")
    void publishSucceeds() {
        Property property = publishable();
        property.publish(PERIOD);

        assertThat(property.getStatus()).isEqualTo(PropertyStatus.ACTIVE);
        assertThat(property.getPublishedAt()).isNotNull();
        assertThat(property.getStatus().isSearchable()).isTrue();
    }

    @Test
    @DisplayName("an illegal transition is rejected with a readable message")
    void illegalTransitionRejected() {
        Property property = draft();
        assertThatThrownBy(() -> property.transitionTo(PropertyStatus.SOLD))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("DRAFT")
                .hasMessageContaining("SOLD");
    }

    @Test
    @DisplayName("floor number above the building's total floors is rejected")
    void floorAboveTotalRejected() {
        Property property = draft();
        assertThatThrownBy(() -> property.updateLayout((short) 2, (short) 2, null, null,
                1000, null, (short) 12, (short) 8, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("total floors");
    }

    @Test
    @DisplayName("replacing images reassigns positions densely from zero")
    void imagePositionsAreDense() {
        Property property = draft();
        property.replaceImages(List.of(
                new PropertyImage("https://cdn.test/a.jpg", null, (short) 9, null, null),
                new PropertyImage("https://cdn.test/b.jpg", null, (short) 9, null, null),
                new PropertyImage("https://cdn.test/c.jpg", null, (short) 3, null, null)));

        assertThat(property.getImages()).extracting(PropertyImage::getPosition)
                .containsExactly((short) 0, (short) 1, (short) 2);
        assertThat(property.coverImage().getUrl()).isEqualTo("https://cdn.test/a.jpg");
    }

    @Test
    @DisplayName("price per sqft prefers carpet area over built-up")
    void pricePerSqftUsesCarpetArea() {
        Property property = draft();
        property.updatePricing(new BigDecimal("1000000"), null, null, false);
        property.updateLayout(null, null, null, null, 1000, 2000, null, null, null);

        assertThat(property.pricePerSqft()).isEqualByComparingTo("1000.00");
    }

    @Test
    @DisplayName("price per sqft is null when no area is recorded")
    void pricePerSqftNullWithoutArea() {
        Property property = draft();
        assertThat(property.pricePerSqft()).isNull();
    }

    @Test
    @DisplayName("a price change marks the listing for reindexing")
    void priceChangeTriggersReindex() {
        Property property = draft();
        assertThat(property.needsReindex()).isFalse();

        property.updatePricing(new BigDecimal("40000.00"), null, null, false);
        assertThat(property.needsReindex()).isTrue();
    }

    @Test
    @DisplayName("an unchanged price does not trigger a reindex")
    void unchangedPriceDoesNotTriggerReindex() {
        Property property = draft();
        property.updatePricing(new BigDecimal("35000.00"), null, null, false);

        assertThat(property.needsReindex())
                .as("re-saving the same price should not cost a reindex")
                .isFalse();
    }

    @Test
    @DisplayName("recording views never triggers a reindex")
    void viewsDoNotTriggerReindex() {
        Property property = draft();
        property.applyViewDelta(5_000);

        assertThat(property.getViewCount()).isEqualTo(5_000);
        assertThat(property.needsReindex()).isFalse();
    }

    @Test
    @DisplayName("replacing amenities with the same set does not trigger a reindex")
    void identicalAmenitiesDoNotTriggerReindex() {
        Property property = draft();
        property.replaceAmenities(EnumSet.of(Amenity.PARKING, Amenity.LIFT));
        assertThat(property.needsReindex()).isTrue();

        Property other = draft();
        other.replaceAmenities(EnumSet.noneOf(Amenity.class));
        assertThat(other.needsReindex()).isFalse();
    }

    @Test
    @DisplayName("publishing starts the listing period")
    void publishSetsExpiry() {
        Property property = publishable();
        property.publish(PERIOD);

        assertThat(property.getExpiresAt()).isAfter(property.getPublishedAt().plus(Duration.ofDays(59)));
        assertThat(property.getRefreshedAt()).isNotNull();
    }

    /** API-15: taking a live listing back to draft and publishing again is not a free refresh. */
    @Test
    @DisplayName("re-publishing within the listing period keeps its expiry and freshness")
    void republishingIsNotARefresh() throws Exception {
        Property property = publishable();
        property.publish(PERIOD);
        var expires = property.getExpiresAt();
        var refreshed = property.getRefreshedAt();
        Thread.sleep(5);

        property.close(PropertyStatus.DRAFT, null);
        property.submitForReview();
        property.publish(PERIOD);

        assertThat(property.getStatus()).isEqualTo(PropertyStatus.ACTIVE);
        assertThat(property.getExpiresAt()).isEqualTo(expires);
        assertThat(property.getRefreshedAt()).isEqualTo(refreshed);
    }

    @Test
    @DisplayName("re-publishing after the period ran out starts a new one")
    void republishingAfterExpiryStartsANewPeriod() throws Exception {
        Property property = publishable();
        property.publish(Duration.ofMillis(1));
        var expires = property.getExpiresAt();
        Thread.sleep(5);
        property.expire();

        property.publish(PERIOD);
        assertThat(property.getExpiresAt()).isAfter(expires.plus(Duration.ofDays(59)));
    }

    @Test
    @DisplayName("refresh pushes the expiry out and counts as a search-visible change")
    void refreshExtendsExpiry() {
        Property property = publishable();
        property.publish(Duration.ofDays(1));
        var before = property.getExpiresAt();

        property.refresh(PERIOD);

        assertThat(property.getExpiresAt()).isAfter(before);
        assertThat(property.needsReindex()).isTrue();
    }

    @Test
    @DisplayName("only a live listing can be refreshed")
    void refreshRequiresActive() {
        assertThatThrownBy(() -> draft().refresh(PERIOD))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("repost");
    }

    @Test
    @DisplayName("an expired listing can be reposted with everything intact")
    void expireThenRepost() {
        Property property = publishable();
        property.publish(PERIOD);

        property.expire();
        assertThat(property.getStatus()).isEqualTo(PropertyStatus.EXPIRED);
        assertThat(property.getStatus().isSearchable()).isFalse();
        assertThat(property.getClosedReason()).isEqualTo("EXPIRED");

        property.publish(PERIOD);
        assertThat(property.getStatus()).isEqualTo(PropertyStatus.ACTIVE);
        assertThat(property.getClosedReason()).isNull();
        assertThat(property.getImages()).hasSize(1);
    }

    @Test
    @DisplayName("closing records why")
    void closeKeepsReason() {
        Property property = publishable();
        property.publish(PERIOD);

        property.close(PropertyStatus.RENTED, "RENTED_ON_NIVAS");

        assertThat(property.getStatus()).isEqualTo(PropertyStatus.RENTED);
        assertThat(property.getClosedReason()).isEqualTo("RENTED_ON_NIVAS");
    }

    @Test
    @DisplayName("closed time is set when the listing leaves the market and cleared on repost")
    void closedTime() {
        for (PropertyStatus closed : List.of(PropertyStatus.SOLD, PropertyStatus.RENTED, PropertyStatus.ARCHIVED,
                PropertyStatus.EXPIRED)) {
            Property property = publishable();
            property.publish(PERIOD);
            assertThat(property.getClosedAt()).isNull();

            if (closed == PropertyStatus.EXPIRED) {
                property.expire();
            } else {
                property.close(closed, null);
            }
            assertThat(property.getClosedAt()).as(closed.name()).isNotNull();
        }

        Property expired = publishable();
        expired.publish(PERIOD);
        expired.expire();
        expired.publish(PERIOD);
        assertThat(expired.getClosedAt()).isNull();

        // Sold, then archived: still closed since the sale.
        Property sold = publishable();
        sold.publish(PERIOD);
        sold.close(PropertyStatus.SOLD, "SOLD_ON_NIVAS");
        java.time.Instant soldAt = sold.getClosedAt();
        sold.close(PropertyStatus.ARCHIVED, null);
        assertThat(sold.getClosedAt()).isEqualTo(soldAt);

        // Back to a draft is not closed.
        Property draft = publishable();
        draft.publish(PERIOD);
        draft.transitionTo(PropertyStatus.DRAFT);
        assertThat(draft.getClosedAt()).isNull();
    }

    @Test
    @DisplayName("a public ref is assigned once and never changed")
    void publicRefIsPermanent() {
        Property property = draft();
        assertThat(property.getPublicRef()).isNull();

        property.assignPublicRef("k7m2x9qa");
        property.assignPublicRef("zzzzzzzz");

        assertThat(property.getPublicRef()).isEqualTo("k7m2x9qa");
        assertThat(property.needsReindex()).isTrue();
    }
}
