package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Wave-2 privacy gate: only something shaped like a RERA registration number is accepted. */
class ReraIdsTest {

    @ParameterizedTest
    @ValueSource(strings = { "PRM/KA/RERA/1251/309/PR/180209/001539", "P51800012345", "UPRERAPRJ12345",
            "RAJ-P-2019-1234", "TN/29/Building/0043/2019", "A1234", "A51800012345", "PR/GJ/AHMEDABAD/AHMEDABAD-CITY/AUDA/RAA1" })
    void registrationNumbersAreAccepted(String value) {
        assertThat(ReraIds.isValid(value)).isTrue();
        assertThat(value.matches(ReraIds.OPTIONAL_PATTERN)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = { "call 9876543210", "PRM/KA/RERA/9876543210", "P5189876543210", "X51800012345",
            "P51800012345/9", "p51800012345", "A9876543210", "rera@seller.in",
            "123456789", "1234/5678", "P51", "PRM KA RERA 1251", "PRM/KA/RERA/1251/309/PR/180209/001539/EXTRA/1",
            "PRM.KA.1251", "९८७६५AB", "" })
    void anythingElseIsRefused(String value) {
        assertThat(ReraIds.isValid(value)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "  " })
    void blankIsAllowedOnTheRequestAndMeansNone(String value) {
        assertThat(value.matches(ReraIds.OPTIONAL_PATTERN)).isTrue();
        assertThat(ReraIds.isValid(value)).isFalse();
    }
}
