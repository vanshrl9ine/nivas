package com.nivas.moderation.checks;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** T-24: near-identical descriptions are within 3 bits; different ones are not. */
class SimHashTest {

    private static final String TEXT = "A bright three bedroom home on a quiet tree-lined street, with cross "
            + "ventilation in every room, a modular kitchen with a utility area, two covered balconies facing the "
            + "park, and a lift to the fourth floor. Ten minutes on foot to the metro and the weekly market.";
    private static final String OTHER = "Spacious villa with a private garden and a terrace that looks over the "
            + "lake. Four bedrooms, each with its own bathroom, a home office, servant quarters, solar water "
            + "heating and two car parks. Gated community with a clubhouse, pool and round-the-clock security.";

    @Test
    void theSameTextInAnotherCaseOrSpacingIsTheSameHash() {
        assertThat(SimHash.of(TEXT)).isEqualTo(SimHash.of(TEXT.toUpperCase().replace(" ", "  ")));
    }

    @Test
    void aSmallEditStaysNear() {
        long original = SimHash.of(TEXT);
        long edited = SimHash.of(TEXT.replace("bright", "sunny"));
        assertThat(SimHash.distance(original, edited)).isLessThanOrEqualTo(SimHash.NEAR);
    }

    @Test
    void anotherHomeIsFar() {
        assertThat(SimHash.distance(SimHash.of(TEXT), SimHash.of(OTHER))).isGreaterThan(SimHash.NEAR);
    }

    @Test
    void shortTextsAreNotHashed() {
        assertThat(SimHash.of("Sunny flat, quiet street, five minutes from the station.")).isNull();
        assertThat(SimHash.of(null)).isNull();
        assertThat(SimHash.of(" ".repeat(300))).isNull();
    }
}
