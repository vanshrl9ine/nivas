package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** DEC-82/82a: the public RERA id rule, the same as the website's publicReraId. */
class ReraIdsTest {

    @ParameterizedTest
    @ValueSource(strings = { "P51800012345", "A51800012345", "PRM/KA/RERA/1251/309/PR/171014/000287",
            "PRM/KA/RERA/1251/309/PR/180209/001539", "UPRERAPRJ12345", "RAJ-P-2019-1234",
            "TN/29/Building/0043/2019", "A1234", "PR GJ AHMEDABAD 1234", "P52100012345",
            // 10 to 13 digits that are not an Indian mobile number.
            "RERA 1234567890", "PRM 5123456789012" })
    void registrationNumbersAreAccepted(String value) {
        assertThat(ReraIds.isValid(value)).isTrue();
        assertThat(ReraIds.publicValue(value)).isEqualTo(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Phone numbers, however they are split or written (fe1-to-be1 cases included).
            "98765/43210", "RERA 98765 43210", "+91 9876543210", "RERA 1 98765 43210", "RERA 98765  43210",
            "RERA ९८७६५४३२१०", "RERA 98765/43210",
            "RERA 98765-43210", "PRM/9876543210", "call 9876543210", "RERA 91 9876543210", "RERA 0 9876543210",
            "RERA 919876543210", "X 98-76-54-32-10", "RERA 98765 ​43210",
            "RERA ９８７６５４３２１０",
            // Shape.
            "123456789", "P51", "rera@seller.in", "PRM.KA.1251", "PRM/KA/RERA/1251/309/PR/171014/000287/EXTRA",
            "only letters here", "", "    " })
    void anythingElseIsRefused(String value) {
        assertThat(ReraIds.isValid(value)).isFalse();
    }

    @Test
    void theStoredValueIsTheNormalisedOne() {
        assertThat(ReraIds.publicValue("  P５１800012345 ")).isEqualTo("P51800012345");
        assertThat(ReraIds.publicValue(null)).isNull();
    }
}
