package com.nivas.savedsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.nivas.common.exception.NotFoundException;
import com.nivas.savedsearch.domain.AlertFrequency;

/** T-15: the alert trigger exists outside production only. */
class AlertAdminControllerTest {

    private final SavedSearchAlertJob job = mock(SavedSearchAlertJob.class);

    @Test
    void inProductionTheTriggerIsNotThere() {
        AlertAdminController production = new AlertAdminController(job, " Production ");

        assertThatThrownBy(() -> production.run(AlertFrequency.DAILY)).isInstanceOf(NotFoundException.class);
        verifyNoInteractions(job);
    }

    @Test
    void elsewhereItRunsThatFrequencyOnTheDigestPath() {
        when(job.run(AlertFrequency.WEEKLY, true)).thenReturn(3);

        var response = new AlertAdminController(job, "staging").run(AlertFrequency.WEEKLY);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody()).containsEntry("sent", 3).containsEntry("frequency", "WEEKLY");
    }
}
