package com.nivas.billing.details;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.nivas.billing.invoice.GstStates;

class GstinTest {

    @Test
    void theT26ExamplesAreValidAndTheBadChecksumIsNot() {
        assertThat(Gstin.isValid("29ABCDE1234F1ZW")).isTrue();
        assertThat(Gstin.isValid("27ABCDE1234F1Z0")).isTrue();
        assertThat(Gstin.isValid("29ABCDE1234F1Z5")).isFalse();
        assertThat(Gstin.stateCode("27ABCDE1234F1Z0")).isEqualTo("27");
    }

    @Test
    void formatStateAndCaseAreChecked() {
        assertThat(Gstin.isValid(null)).isFalse();
        assertThat(Gstin.isValid("29ABCDE1234F1Z")).as("too short").isFalse();
        assertThat(Gstin.isValid("29abcde1234f1zw")).as("lower case").isFalse();
        assertThat(Gstin.isValid("99ABCDE1234F1ZW")).as("no such state").isFalse();
        assertThat(Gstin.isValid("29ABCDE1234F1XW")).as("the 14th character is always Z").isFalse();
        // A valid one for every state code differs only in the code and the check character.
        assertThat(Gstin.isValid("27ABCDE1234F1Z" + Gstin.checkCharacter("27ABCDE1234F1Z"))).isTrue();
    }

    @Test
    void statesAreNamedAndFoundByName() {
        assertThat(GstStates.name("29")).isEqualTo("Karnataka");
        assertThat(GstStates.label("27")).isEqualTo("Maharashtra (27)");
        assertThat(GstStates.codeOf(" maharashtra ")).contains("27");
        assertThat(GstStates.codeOf("Andaman & Nicobar Islands")).contains("35");
        assertThat(GstStates.codeOf("29")).contains("29");
        assertThat(GstStates.codeOf("Atlantis")).isEmpty();
    }
}
