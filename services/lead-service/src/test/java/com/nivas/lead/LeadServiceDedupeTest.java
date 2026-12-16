package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.config.LeadProperties;
import com.nivas.contracts.identity.Role;
import com.nivas.lead.domain.Lead;
import com.nivas.lead.dto.LeadDtos.CreateLeadRequest;
import com.nivas.listing.ListingDirectory;
import com.nivas.listing.ListingRef;
import com.nivas.listing.ListingRefRepository;
import com.nivas.security.AppUserPrincipal;

/** The create path's dedupe decisions, without a database. */
class LeadServiceDedupeTest {

    private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");

    private final LeadRepository leads = mock(LeadRepository.class);
    private final ListingDirectory directory = mock(ListingDirectory.class);
    private final ListingRefRepository listings = mock(ListingRefRepository.class);
    private final LeadEvents events = mock(LeadEvents.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final ListingRef listing = mock(ListingRef.class);
    private final UUID listingId = UUID.randomUUID();

    private LeadService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0))
                .doInTransaction(null));
        when(listing.getId()).thenReturn(listingId);
        when(directory.requireEnquirable(listingId)).thenReturn(listing);
        when(listings.findById(listingId)).thenReturn(Optional.of(listing));
        when(leads.saveAndFlush(any(Lead.class))).thenAnswer(inv -> inv.getArgument(0));
        service = new LeadService(leads, directory, listings, events, mock(JdbcTemplate.class), tx,
                new LeadProperties(null, Duration.ofHours(24), null, null), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void sameAnonymousPhoneWithinWindowReturnsExistingLead() {
        Lead existing = lead("p:9876543210");
        when(leads.findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(listingId,
                "p:9876543210", NOW.minus(Duration.ofHours(24)))).thenReturn(Optional.of(existing));

        Lead result = service.create(listingId, request("+919876543210"), null, null);

        assertThat(result).isSameAs(existing);
        verify(leads, never()).saveAndFlush(any());
        verifyNoInteractions(events);
    }

    @Test
    void signedInSeekerIsMatchedByUserId() {
        UUID seeker = UUID.randomUUID();
        Lead existing = lead("u:" + seeker);
        when(leads.findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(eq(listingId),
                eq("u:" + seeker), any())).thenReturn(Optional.of(existing));

        Lead result = service.create(listingId, request("9000000000"),
                AppUserPrincipal.fromClaims(seeker, "s@example.test", Role.SEEKER), null);

        assertThat(result).isSameAs(existing);
        verifyNoInteractions(events);
    }

    @Test
    void noRecentLeadCreatesOneAndPublishes() {
        when(leads.findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(any(), anyString(), any()))
                .thenReturn(Optional.empty());

        Lead result = service.create(listingId, request("9876543210"), null, "key-1");

        assertThat(result.getDedupeKey()).isEqualTo("p:9876543210");
        assertThat(result.getIdempotencyKey()).isEqualTo("key-1");
        verify(events).created(result);
    }

    @Test
    void idempotencyKeyReplayShortCircuitsBeforeListingCheck() {
        Lead existing = lead("p:9876543210");
        when(leads.findByListingIdAndDedupeKeyAndIdempotencyKey(listingId, "p:9876543210", "key-1"))
                .thenReturn(Optional.of(existing));

        assertThat(service.create(listingId, request("9876543210"), null, "key-1")).isSameAs(existing);
        verifyNoInteractions(directory, events);
    }

    /** API-6: the same key from someone else, or for another listing, is a different request. */
    @Test
    void idempotencyKeyIsScopedToTheCallerAndListing() {
        Lead someoneElses = lead("u:" + UUID.randomUUID());
        when(leads.findByListingIdAndDedupeKeyAndIdempotencyKey(any(), anyString(), eq("key-1")))
                .thenAnswer(inv -> inv.getArgument(1).equals(someoneElses.getDedupeKey())
                        ? Optional.of(someoneElses) : Optional.empty());
        when(leads.findFirstByListingIdAndDedupeKeyAndCreatedAtAfterOrderByCreatedAtDesc(any(), anyString(), any()))
                .thenReturn(Optional.empty());

        Lead result = service.create(listingId, request("9876543210"), null, "key-1");

        assertThat(result).isNotSameAs(someoneElses);
        assertThat(result.getDedupeKey()).isEqualTo("p:9876543210");
        verify(events).created(result);
    }

    /** API-21: a seller asking about their own listing only inflates their own numbers. */
    @Test
    void ownersCannotEnquireAboutTheirOwnListing() {
        UUID owner = UUID.randomUUID();
        when(listing.isOwnedBy(owner)).thenReturn(true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.create(listingId, request("9000000000"),
                        AppUserPrincipal.fromClaims(owner, "o@example.test", Role.OWNER), null))
                .isInstanceOf(com.nivas.common.exception.BadRequestException.class)
                .hasMessageContaining("your own listing");
        verify(leads, never()).saveAndFlush(any());
        verifyNoInteractions(events);
    }

    private Lead lead(String dedupeKey) {
        return new Lead(listing, null, "A", "a@example.test", "9876543210", null, null, null, dedupeKey);
    }

    private static CreateLeadRequest request(String phone) {
        return new CreateLeadRequest("Asha", "asha@example.test", phone, "Is it available?", null);
    }
}
