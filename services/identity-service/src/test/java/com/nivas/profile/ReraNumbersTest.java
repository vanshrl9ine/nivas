package com.nivas.profile;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** F-30 (BE3-16): agent RERA numbers per state, else the DEC-82 / DEC-82a rule. */
class ReraNumbersTest {

    @Test
    void knownStatesUseTheirOwnFormat() {
        assertThat(ReraNumbers.normalise(" a51800012345 ", "Maharashtra")).contains("A51800012345");
        assertThat(ReraNumbers.normalise("A51800012345", "MH")).contains("A51800012345");
        assertThat(ReraNumbers.normalise("P51800012345", "Maharashtra")).isEmpty();
        assertThat(ReraNumbers.normalise("PRM/KA/RERA/1251/309/AG/180523/001234", "Karnataka"))
                .contains("PRM/KA/RERA/1251/309/AG/180523/001234");
        assertThat(ReraNumbers.normalise("A51800012345", "karnataka")).isEmpty();
    }

    @Test
    void otherStatesTakeTheSharedShape() {
        assertThat(ReraNumbers.normalise("AGGOA12345", "Goa")).contains("AGGOA12345");
        assertThat(ReraNumbers.normalise("RAJ/A/2019/1234", null)).contains("RAJ/A/2019/1234");
        // A phone number, in any spelling, is not a registration number.
        assertThat(ReraNumbers.normalise("9876543210", "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("PH9876543210", "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("RAJ/98765/43210", "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("RERA 1 98765  43210", "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("+91 9876543210", "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("AGENTS ONLY", "Goa")).as("no digit").isEmpty();
        assertThat(ReraNumbers.normalise("P51800012345", "Goa")).as("an 11-digit MahaRERA-style run")
                .contains("P51800012345");
        assertThat(ReraNumbers.normalise("RAJ A 2019 1234", "Goa")).contains("RAJ A 2019 1234");
        assertThat(ReraNumbers.normalise("AB 1", "Goa")).as("under 5 characters").isEmpty();
        assertThat(ReraNumbers.normalise("12345", "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("A".repeat(51), "Goa")).isEmpty();
        assertThat(ReraNumbers.normalise("   ", "Goa")).isEmpty();
    }
}
