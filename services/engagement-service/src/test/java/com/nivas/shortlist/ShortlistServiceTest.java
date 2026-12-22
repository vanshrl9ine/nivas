package com.nivas.shortlist;

import static com.nivas.listingref.TestListings.listing;
import static com.nivas.listingref.TestListings.snapshot;
import static com.nivas.listingref.TestListings.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.listingref.ListingClient;
import com.nivas.listingref.ListingRef;
import com.nivas.listingref.ListingRefRepository;
import com.nivas.listingref.ListingReplica;
import com.nivas.shortlist.domain.Shortlist;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonResponse;
import com.nivas.shortlist.dto.ShortlistDtos.ComparisonRow;
import com.nivas.users.DeletedUsers;

/** Comparison and saving, rendered from the replica rather than the search index. */
class ShortlistServiceTest {

    private final ShortlistRepository shortlists = mock(ShortlistRepository.class);
    private final ListingRefRepository refs = mock(ListingRefRepository.class);
    private final ListingClient listingClient = mock(ListingClient.class);
    private ShortlistService service;

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID gone = UUID.randomUUID();
    private final UUID unknown = UUID.randomUUID();
    private final UUID draft = UUID.randomUUID();
    private final UUID inReview = UUID.randomUUID();
    /** A listing still carrying the withdrawn paid badge in its snapshot. */
    private final UUID verifiedBefore = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        ListingReplica replica = new ListingReplica(refs, Clock.systemUTC());
        service = new ShortlistService(shortlists, replica, listingClient, mock(DeletedUsers.class),
                mock(PlatformTransactionManager.class));

        when(refs.findByIdIn(any())).thenReturn(List.of(
                ref(listing(a)),
                ref(with(listing(b), "price", 45000, "bedrooms", 3)),
                ref(with(listing(gone), "status", "RENTED")),
                ref(with(listing(draft), "status", "DRAFT", "publishedAt", null)),
                ref(with(listing(inReview), "status", "PENDING_REVIEW", "publishedAt", null)),
                ref(with(listing(verifiedBefore), "verified", true))));
    }

    private static ListingRef ref(Map<String, Object> fields) {
        return com.nivas.listingref.TestListings.ref(fields);
    }

    @Test
    @DisplayName("fewer than two, or more than four, is a bad request")
    void compareBounds() {
        assertThatThrownBy(() -> service.compare(List.of(a))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> service.compare(List.of(a, b, gone, unknown, UUID.randomUUID())))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    @DisplayName("rows that differ are marked; rows that agree are not")
    void compareMarksDifferences() {
        ComparisonResponse response = service.compare(List.of(a, b));

        assertThat(row(response, "Price").differs()).isTrue();
        assertThat(row(response, "Bedrooms").values()).containsExactly("2", "3");
        assertThat(row(response, "City").differs()).isFalse();
        assertThat(response.differingCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("no row or card claims a listing is verified (DEC-05, DEC-112 b)")
    void compareMakesNoVerifiedClaim() {
        ComparisonResponse response = service.compare(List.of(a, b, verifiedBefore));

        assertThat(response.rows()).extracting(r -> r.label()).doesNotContain("Verified")
                .containsExactly("Availability", "Price", "Price per sq.ft", "Bedrooms", "Bathrooms", "Area (sq.ft)",
                        "Furnishing", "Possession", "Locality", "City", "Photos");
        assertThat(response.listings()).hasSize(3).allSatisfy(card -> assertThat(card.verified()).isFalse());
    }

    @Test
    @DisplayName("an off-market listing is compared and flagged; an unknown id is dropped")
    void compareShowsUnavailable() {
        ComparisonResponse response = service.compare(List.of(a, gone, unknown));

        assertThat(response.listings()).extracting(c -> c.id()).containsExactly(a.toString(), gone.toString());
        assertThat(response.listings().get(1).available()).isFalse();
        assertThat(row(response, "Availability").values()).containsExactly("Available", "No longer available");
    }

    @Test
    @DisplayName("two ids of which only one is known is not a comparison")
    void compareNeedsTwoKnown() {
        assertThatThrownBy(() -> service.compare(List.of(a, unknown))).isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("the saved list keeps an off-market listing, marked unavailable, in saved order")
    void savedKeepsUnavailable() {
        UUID user = UUID.randomUUID();
        when(shortlists.findByUserIdOrderByCreatedAtDesc(user)).thenReturn(List.of(
                new Shortlist(user, gone, "the one with the balcony"),
                new Shortlist(user, a, null),
                new Shortlist(user, unknown, null)));

        var saved = service.saved(user);

        assertThat(saved).extracting(s -> s.listing().id())
                .containsExactly(gone.toString(), a.toString(), unknown.toString());
        assertThat(saved.get(0).listing().available()).isFalse();
        assertThat(saved.get(0).note()).isEqualTo("the one with the balcony");
        assertThat(saved.get(2).listing().status()).as("never replicated").isNull();
        assertThat(saved.get(2).listing().available()).isFalse();
    }

    @Test
    @DisplayName("saving an id listing-service says does not exist is a 404")
    void saveUnknownListing() {
        when(refs.existsById(unknown)).thenReturn(false);
        when(listingClient.snapshot(unknown)).thenReturn(new ListingClient.Lookup(Optional.empty(), true));

        assertThatThrownBy(() -> service.save(UUID.randomUUID(), unknown, null))
                .isInstanceOf(NotFoundException.class);
        verify(shortlists, never()).save(any());
    }

    @Test
    @DisplayName("listing-service being down does not stop a buyer saving")
    void saveWhenListingServiceDown() {
        UUID user = UUID.randomUUID();
        when(refs.existsById(unknown)).thenReturn(false);
        when(listingClient.snapshot(unknown)).thenReturn(new ListingClient.Lookup(Optional.empty(), false));
        when(shortlists.findByUserIdAndPropertyId(user, unknown)).thenReturn(Optional.empty());

        service.save(user, unknown, "saw it on the way to work");

        verify(shortlists).save(any(Shortlist.class));
    }

    @Test
    @DisplayName("a listing not yet replicated is read through once and folded into the replica")
    void saveReadsThrough() {
        UUID fresh = UUID.randomUUID();
        when(refs.existsById(fresh)).thenReturn(false);
        when(refs.findById(fresh)).thenReturn(Optional.empty());
        when(listingClient.snapshot(fresh))
                .thenReturn(new ListingClient.Lookup(Optional.of(snapshot(listing(fresh))), true));
        when(shortlists.findByUserIdAndPropertyId(any(), any())).thenReturn(Optional.empty());

        service.save(UUID.randomUUID(), fresh, null);

        verify(refs).save(any(ListingRef.class));
        verify(shortlists).save(any(Shortlist.class));
    }

    @Test
    @DisplayName("API-5: a listing that was never published is not shown in a comparison")
    void compareHidesUnpublished() {
        ComparisonResponse response = service.compare(List.of(a, draft, inReview, b));

        assertThat(response.listings()).extracting(c -> c.id()).containsExactly(a.toString(), b.toString());
        assertThatThrownBy(() -> service.compare(List.of(a, draft))).isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("API-5: a never-published listing cannot be saved, and renders as unavailable if it was")
    void unpublishedCannotBeSaved() {
        when(refs.existsById(draft)).thenReturn(true);
        when(refs.findById(draft)).thenReturn(Optional.of(ref(with(listing(draft), "status", "DRAFT",
                "publishedAt", null))));
        // Even when listing-service cannot be asked: the replica knows it as a draft.
        when(listingClient.snapshot(draft)).thenReturn(new ListingClient.Lookup(Optional.empty(), false));

        assertThatThrownBy(() -> service.save(UUID.randomUUID(), draft, null))
                .isInstanceOf(NotFoundException.class);
        verify(shortlists, never()).save(any());

        UUID user = UUID.randomUUID();
        when(shortlists.findByUserIdOrderByCreatedAtDesc(user)).thenReturn(List.of(new Shortlist(user, draft, null)));
        var saved = service.saved(user).getFirst().listing();
        assertThat(saved.status()).isNull();
        assertThat(saved.title()).isNull();
        assertThat(saved.price()).isNull();
    }

    @Test
    @DisplayName("API-5: listing-service answering with a draft is a 404, not a save")
    void unpublishedReadThroughIsNotFound() {
        UUID fresh = UUID.randomUUID();
        when(refs.existsById(fresh)).thenReturn(false);
        when(refs.findById(fresh)).thenReturn(Optional.empty());
        when(listingClient.snapshot(fresh)).thenReturn(new ListingClient.Lookup(
                Optional.of(snapshot(with(listing(fresh), "status", "DRAFT", "publishedAt", null))), true));

        assertThatThrownBy(() -> service.save(UUID.randomUUID(), fresh, null))
                .isInstanceOf(NotFoundException.class);
        verify(shortlists, never()).save(any());
    }

    @Test
    @DisplayName("a draft that listing-service says is now live is saved, and its replica row is left to its events")
    void aDraftPublishedAMomentAgoCanBeSaved() {
        when(refs.existsById(draft)).thenReturn(true);
        when(refs.findById(draft)).thenReturn(Optional.of(ref(with(listing(draft), "status", "DRAFT",
                "publishedAt", null))));
        when(listingClient.snapshot(draft))
                .thenReturn(new ListingClient.Lookup(Optional.of(snapshot(listing(draft))), true));
        when(shortlists.findByUserIdAndPropertyId(any(), any())).thenReturn(Optional.empty());

        service.save(UUID.randomUUID(), draft, null);

        verify(shortlists).save(any(Shortlist.class));
        verify(refs, never()).save(any());
    }

    private static ComparisonRow row(ComparisonResponse response, String label) {
        return response.rows().stream().filter(r -> r.label().equals(label)).findFirst().orElseThrow();
    }
}
