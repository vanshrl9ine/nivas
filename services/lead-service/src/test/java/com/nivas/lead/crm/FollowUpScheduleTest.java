package com.nivas.lead.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.nivas.common.exception.BadRequestException;
import com.nivas.config.LeadProperties;
import com.nivas.contracts.identity.Role;
import com.nivas.lead.LeadEvents;
import com.nivas.lead.LeadNoteRepository;
import com.nivas.lead.LeadRepository;
import com.nivas.lead.domain.Lead;
import com.nivas.listing.ListingRef;
import com.nivas.security.AppUserPrincipal;

/** API-21: when a follow-up may be scheduled. */
class FollowUpScheduleTest {

    private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");

    private final LeadRepository leads = mock(LeadRepository.class);
    private final ListingRef listing = mock(ListingRef.class);
    private final UUID owner = UUID.randomUUID();
    private final UUID leadId = UUID.randomUUID();
    private final AppUserPrincipal principal = AppUserPrincipal.fromClaims(owner, "o@example.test", Role.OWNER);
    private LeadCrmService service;

    @BeforeEach
    void setUp() {
        when(listing.isOwnedBy(owner)).thenReturn(true);
        Lead lead = new Lead(listing, null, "A", "a@example.test", "9876543210", null, null, null, "p:9876543210");
        when(leads.findWithListing(leadId)).thenReturn(Optional.of(lead));
        when(leads.saveAndFlush(any(Lead.class))).thenAnswer(inv -> inv.getArgument(0));
        service = new LeadCrmService(leads, mock(LeadNoteRepository.class), mock(LeadEvents.class),
                new LeadProperties(null, Duration.ofHours(24), null, null, null), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void aTimeLongPastIsRefused() {
        assertThatThrownBy(() -> service.scheduleFollowUp(leadId, Instant.parse("2020-01-01T10:00:00Z"), principal))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("past");
    }

    @Test
    void nowOrJustBeforeIsARemindMeNow() {
        assertThat(service.scheduleFollowUp(leadId, NOW.minusSeconds(60), principal).followUpAt())
                .isEqualTo(NOW.minusSeconds(60));
    }

    @Test
    void clearingAndTheFutureAreFine() {
        assertThat(service.scheduleFollowUp(leadId, NOW.plus(Duration.ofDays(2)), principal).followUpAt())
                .isEqualTo(NOW.plus(Duration.ofDays(2)));
        assertThat(service.scheduleFollowUp(leadId, null, principal).followUpAt()).isNull();
    }
}
