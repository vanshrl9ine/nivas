package com.nivas.listingref;

import static com.nivas.listingref.TestListings.listing;
import static com.nivas.listingref.TestListings.snapshot;
import static com.nivas.listingref.TestListings.with;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nivas.contracts.listing.PropertyStatus;

/** The replica's convergence rule: newest version wins, whatever the delivery order. */
class ListingRefTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final UUID id = UUID.randomUUID();

    @Test
    @DisplayName("a newer version replaces the replica")
    void newerVersionApplies() {
        ListingRef ref = new ListingRef(id);
        ref.apply(snapshot(with(listing(id), "version", 1, "price", 30000)), NOW);

        assertThat(ref.apply(snapshot(with(listing(id), "version", 2, "price", 28000)), NOW)).isTrue();
        assertThat(ref.getPrice()).isEqualByComparingTo("28000");
        assertThat(ref.getVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("an older or equal version arriving late changes nothing")
    void staleVersionIgnored() {
        ListingRef ref = new ListingRef(id);
        ref.apply(snapshot(with(listing(id), "version", 5, "status", "RENTED")), NOW);

        assertThat(ref.apply(snapshot(with(listing(id), "version", 4, "status", "ACTIVE")), NOW)).isFalse();
        assertThat(ref.apply(snapshot(with(listing(id), "version", 5, "status", "ACTIVE")), NOW)).isFalse();
        assertThat(ref.getStatus()).isEqualTo(PropertyStatus.RENTED);
        assertThat(ref.isActive()).isFalse();
    }

    @Test
    @DisplayName("first-seen-active is set once and never moves")
    void firstSeenActiveIsSticky() {
        ListingRef ref = new ListingRef(id);
        ref.apply(snapshot(with(listing(id), "version", 1, "status", "PENDING_REVIEW")), NOW);
        assertThat(ref.hasBeenSeenActive()).isFalse();

        ref.apply(snapshot(with(listing(id), "version", 2, "status", "ACTIVE")), NOW);
        ref.apply(snapshot(with(listing(id), "version", 3, "status", "EXPIRED")), NOW.plusSeconds(60));
        ref.apply(snapshot(with(listing(id), "version", 4, "status", "ACTIVE")), NOW.plusSeconds(120));

        assertThat(ref.getFirstSeenActiveAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("built-up area stands in when carpet area is missing")
    void areaFallsBackToBuiltUp() {
        ListingRef ref = new ListingRef(id);
        ref.apply(snapshot(with(listing(id), "carpetAreaSqft", null, "builtUpAreaSqft", 1300)), NOW);

        assertThat(ref.getAreaSqft()).isEqualTo(1300);
    }

    @Test
    @DisplayName("an inactive listing renders as an unavailable card, not an error")
    void inactiveCardIsUnavailable() {
        ListingRef ref = new ListingRef(id);
        ref.apply(snapshot(with(listing(id), "status", "SOLD")), NOW);

        ListingCard card = ListingCard.of(ref);
        assertThat(card.available()).isFalse();
        assertThat(card.status()).isEqualTo("SOLD");
        assertThat(card.title()).isEqualTo("2 BHK in Koramangala");
    }
}
