package com.nivas.catalog.snapshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nivas.catalog.PropertyPriceChangeRepository;
import com.nivas.catalog.domain.Property;

class PriceDropTest {

    private final PropertyPriceChangeRepository changes = mock(PropertyPriceChangeRepository.class);
    private final ListingSnapshots snapshots = new ListingSnapshots(changes, null,
            Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC), null, null);

    private Property listingAt(String price) {
        Property p = mock(Property.class);
        when(p.getId()).thenReturn(UUID.randomUUID());
        when(p.getPrice()).thenReturn(new BigDecimal(price));
        return p;
    }

    @Test
    void dropFromPeakToOneDecimal() {
        Property p = listingAt("45000");
        when(changes.peakPriceSince(eq(p.getId()), any())).thenReturn(Optional.of(new BigDecimal("50000")));

        assertThat(snapshots.priceDropPercent(p)).isEqualByComparingTo("10.0");
    }

    @Test
    void noHistoryOrARiseIsZero() {
        Property p = listingAt("45000");
        when(changes.peakPriceSince(eq(p.getId()), any())).thenReturn(Optional.empty());
        assertThat(snapshots.priceDropPercent(p)).isEqualByComparingTo("0");

        when(changes.peakPriceSince(eq(p.getId()), any())).thenReturn(Optional.of(new BigDecimal("40000")));
        assertThat(snapshots.priceDropPercent(p)).isEqualByComparingTo("0");
    }
}
