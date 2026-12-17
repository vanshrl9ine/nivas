package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.nivas.contracts.events.LeadEvent;
import com.nivas.lead.domain.Lead;

class PromotionTokensTest {

    @Test
    void tokensUpToTheLimitAreKeptAsSentAndLongerOnesRefused() {
        assertThat(PromotionTokens.check(null)).isNull();
        assertThat(PromotionTokens.check("  ")).isNull();
        assertThat(PromotionTokens.check(" v1.abc.def ")).isEqualTo("v1.abc.def");
        assertThat(PromotionTokens.check("x".repeat(512))).hasSize(512);
        assertThatThrownBy(() -> PromotionTokens.check("x".repeat(513)))
                .isInstanceOfSatisfying(PromotionTokens.InvalidParameter.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("invalid_parameter");
                    assertThat(ex.getErrors()).singleElement()
                            .satisfies(error -> assertThat(error.field()).isEqualTo("promotionToken"));
                });
    }

    @Test
    void aClientLabelIsOnlyALabel() {
        assertThat(LeadService.clientLabel(" app ")).isEqualTo("app");
        assertThat(LeadService.clientLabel(" ")).isNull();
        // Whatever the label says, the lead's kind is set by lead-service.
        Lead lead = new Lead(null, null, "A", "a@example.test", "+919800000000", null, "CONTACT_REVEAL", null, "p:1");
        assertThat(lead.getSource()).isEqualTo(LeadEvent.Source.ENQUIRY);
        assertThat(lead.isContactReveal()).isFalse();
        assertThat(lead.attributed(LeadEvent.Source.CONTACT_REVEAL, true, "t").isContactReveal()).isTrue();
    }
}
