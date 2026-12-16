package com.nivas.savedsearch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Review B3-W2-2: the DEC-78 (a) contact rules on seller text in alerts. */
class ContactRedactionTest {

    @Test
    void phonesAreHiddenInAnySpelling() {
        for (String text : new String[] { "Call 9876543210", "call 98765 43210", "+91-98765-43210",
                "98765​43210", "९८७६५४३२१०", "９８７６５４３２１０", "080 / 4123 / 4567" }) {
            assertThat(ContactRedaction.redact(text)).as(text).contains(ContactRedaction.HIDDEN)
                    .doesNotContainPattern("[0-9]{4}");
        }
    }

    @Test
    void emailsAreHiddenSpacedOrSpelled() {
        for (String text : new String[] { "ravi.k@mail.com", "ravi @ mail . com", "ravi (at) mail (dot) com",
                "ravi [at] mail [dot] in", "ravi at mail dot com", "write to ravi at mail.com" }) {
            assertThat(ContactRedaction.redact(text)).as(text).contains(ContactRedaction.HIDDEN)
                    .doesNotContain("mail");
        }
    }

    @Test
    void pricesAreasAndOrdinaryWordsStay() {
        for (String text : new String[] { "₹21,000 per month", "2 BHK, 1100 sqft, ₹1,20,00,000", "Flat at Indiranagar",
                "Sector 21, Phase 2", "Near the metro. Quiet street", "Koramangala" }) {
            assertThat(ContactRedaction.redact(text)).as(text).doesNotContain(ContactRedaction.HIDDEN);
        }
        assertThat(ContactRedaction.redact(null)).isNull();
    }

    @Test
    void headlinesAreBuiltFromTheListingFields() {
        assertThat(ListingHeadline.of("APARTMENT", (short) 2, "RENT", "Indiranagar", "Bengaluru"))
                .isEqualTo("2 BHK Apartment for rent in Indiranagar, Bengaluru");
        assertThat(ListingHeadline.of("STUDIO", (short) 1, "SALE", null, "Pune")).isEqualTo("Studio for sale in Pune");
        assertThat(ListingHeadline.of(null, null, null, null, null)).isEqualTo("Home");
        assertThat(ListingHeadline.of("VILLA", (short) 4, "SALE", "Call 9876543210", "Goa"))
                .isEqualTo("4 BHK Villa for sale in Goa");
    }
}
