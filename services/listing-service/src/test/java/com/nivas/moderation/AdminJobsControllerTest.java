package com.nivas.moderation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.nivas.catalog.lifecycle.ListingExpiryRun;
import com.nivas.common.exception.NotFoundException;

/** T-27 (BE1-19): the expiry trigger runs the job now, except in production. */
class AdminJobsControllerTest {

    private final ListingExpiryRun run = mock(ListingExpiryRun.class);

    @Test
    void outsideProductionItRunsTheJobNow() {
        when(run.run()).thenReturn(new ListingExpiryRun.Result(2, 3));

        assertThat(new AdminJobsController(run, "staging").runExpiry())
                .isEqualTo(new ListingExpiryRun.Result(2, 3));
        assertThat(new AdminJobsController(run, "test").runExpiry().reminded()).isEqualTo(3);
    }

    @Test
    void inProductionTheRouteDoesNotExist() {
        assertThatThrownBy(() -> new AdminJobsController(run, " Production ").runExpiry())
                .isInstanceOf(NotFoundException.class);
        verifyNoInteractions(run);
    }
}
