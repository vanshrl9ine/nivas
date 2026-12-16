package com.nivas.lead.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.nivas.common.exception.BadRequestException;

/** API-21: the seller CRM's status funnel. */
class LeadTest {

    @ParameterizedTest
    @CsvSource({ "NEW, CONTACTED", "NEW, QUALIFIED", "NEW, CLOSED", "NEW, SPAM", "CONTACTED, QUALIFIED",
            "CONTACTED, CLOSED", "QUALIFIED, CONTACTED", "QUALIFIED, CLOSED", "CLOSED, CONTACTED",
            "CLOSED, QUALIFIED", "CONTACTED, SPAM", "SPAM, NEW" })
    void movesThroughTheFunnel(LeadStatus from, LeadStatus to) {
        Lead lead = leadIn(from);
        assertThat(lead.moveTo(to)).isTrue();
        assertThat(lead.getStatus()).isEqualTo(to);
    }

    @ParameterizedTest
    @CsvSource({ "CLOSED, NEW", "CONTACTED, NEW", "QUALIFIED, NEW", "SPAM, QUALIFIED", "SPAM, CONTACTED",
            "SPAM, CLOSED", "CLOSED, SPAM" })
    void refusesMovesThatRewriteHistory(LeadStatus from, LeadStatus to) {
        Lead lead = leadIn(from);
        assertThatThrownBy(() -> lead.moveTo(to)).isInstanceOf(BadRequestException.class)
                .hasMessageContaining(from.name()).hasMessageContaining(to.name());
        assertThat(lead.getStatus()).isEqualTo(from);
    }

    @Test
    void stayingPutIsNotAChange() {
        assertThat(leadIn(LeadStatus.CLOSED).moveTo(LeadStatus.CLOSED)).isFalse();
    }

    private static Lead leadIn(LeadStatus status) {
        Lead lead = new Lead(null, null, "A", "a@example.test", "9876543210", null, null, null, "p:9876543210");
        // The shortest legal path to each state.
        switch (status) {
            case NEW -> { }
            case CONTACTED, QUALIFIED, CLOSED, SPAM -> lead.moveTo(status);
        }
        return lead;
    }
}
