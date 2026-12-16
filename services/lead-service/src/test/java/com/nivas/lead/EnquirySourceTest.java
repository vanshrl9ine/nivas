package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class EnquirySourceTest {

    @Test
    void anEnquiryKeepsItsLabelButCannotClaimToBeAReveal() {
        assertThat(LeadService.enquirySource("app")).isEqualTo("app");
        assertThat(LeadService.enquirySource(" WEB ")).isEqualTo("WEB");
        assertThat(LeadService.enquirySource(null)).isNull();
        assertThat(LeadService.enquirySource(" ")).isNull();
        assertThat(LeadService.enquirySource("contact_reveal")).isNull();
        assertThat(LeadService.enquirySource(" CONTACT_REVEAL ")).isNull();
    }
}
