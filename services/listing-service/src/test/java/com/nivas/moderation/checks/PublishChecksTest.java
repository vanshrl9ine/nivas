package com.nivas.moderation.checks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nivas.catalog.domain.Property;
import com.nivas.common.exception.ValidationException;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.moderation.ListingFlags;

/** F-26 (BE1-18): the refusals in text and the price outlier rule, without a database. */
class PublishChecksTest {

    private final PriceStats stats = mock(PriceStats.class);
    private final ListingFlags flags = mock(ListingFlags.class);
    private final PublishChecks checks = new PublishChecks(mock(JdbcTemplate.class), flags, stats);
    private final Instant now = Instant.parse("2026-12-16T10:00:00Z");

    private static Property listing(String description, int price) {
        Property property = new Property(UUID.randomUUID(), "Bright 3 BHK near the metro", ListingType.RENT,
                PropertyType.APARTMENT, new BigDecimal(price), "Bengaluru", "Karnataka");
        property.updateBasics("Bright 3 BHK near the metro", description, PropertyType.APARTMENT, ListingType.RENT);
        property.updateLayout((short) 3, (short) 2, null, null, 1300, null, null, null, null);
        return property;
    }

    private void median(long count, int median) {
        when(stats.lookup(any())).thenReturn(Optional.of(new PriceStats.Stats(count, new BigDecimal(median),
                null, null)));
    }

    @Test
    void contactDetailsInTheDescriptionAreAFieldError() {
        assertThatThrownBy(() -> checks.requireAllowed(listing("Call 98 765 43210 for a visit", 52000)))
                .isInstanceOfSatisfying(ValidationException.class, e -> {
                    assertThat(e.getErrors()).singleElement().satisfies(error -> {
                        assertThat(error.field()).isEqualTo("description");
                        assertThat(error.code()).isEqualTo(PublishChecks.CONTACT_DETAILS);
                        assertThat(error.message()).isEqualTo(
                                "Contact details can't go in the description. Seekers reach you through Nivas.");
                    });
                });
        // No locality: there is no own copy to look for.
        assertThatCode(() -> checks.requireAllowed(listing("1200 sqft, rent ₹52,000, PIN 560034", 52000)))
                .doesNotThrowAnyException();
    }

    @Test
    void aPriceUnder30PercentOrOver300PercentOfTheMedianIsAWarning() {
        median(6, 52000);
        for (int price : List.of(2000, 15000, 160000)) {
            assertThatThrownBy(() -> checks.checkPrice(listing("", price), "bengaluru", "bengaluru-koramangala",
                    List.of(), now))
                    .as("₹%d", price)
                    .isInstanceOfSatisfying(PublishChecks.PublishWarning.class, warning -> {
                        assertThat(warning.getCode()).isEqualTo("publish_warning");
                        assertThat(warning.getStatus().value()).isEqualTo(422);
                        assertThat(warning.getExtraProperties()).isEqualTo(Map.of("warnings",
                                List.of(Map.of("code", "PRICE_OUTLIER", "median", new BigDecimal(52000)))));
                    });
        }
        for (int price : List.of(15600, 52000, 156000)) {
            assertThatCode(() -> checks.checkPrice(listing("", price), "bengaluru", "bengaluru-koramangala",
                    List.of(), now)).as("₹%d", price).doesNotThrowAnyException();
        }
        verify(flags, never()).raiseOnce(any(), anyString(), anyString(), any());
    }

    @Test
    void aConfirmedOutlierIsFlaggedInstead() {
        median(6, 52000);
        Property cheap = listing("", 2000);

        checks.checkPrice(cheap, "bengaluru", "bengaluru-koramangala", List.of("PRICE_OUTLIER"), now);

        verify(flags).raiseOnce(eq(cheap.getId()), eq("PRICE_OUTLIER"), anyString(), eq(now));
    }

    @Test
    void fewComparablesOrNoStatsMeanNoCheck() {
        median(4, 52000);
        assertThatCode(() -> checks.checkPrice(listing("", 2000), "bengaluru", "bengaluru-koramangala", List.of(),
                now)).doesNotThrowAnyException();
        when(stats.lookup(any())).thenReturn(Optional.empty());
        assertThatCode(() -> checks.checkPrice(listing("", 2000), "bengaluru", "bengaluru-koramangala", List.of(),
                now)).doesNotThrowAnyException();
        // Without a locality there is no median to compare with.
        median(6, 52000);
        assertThatCode(() -> checks.checkPrice(listing("", 2000), "bengaluru", null, List.of(), now))
                .doesNotThrowAnyException();
    }
}
