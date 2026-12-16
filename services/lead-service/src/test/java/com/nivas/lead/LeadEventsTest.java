package com.nivas.lead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import com.nivas.contracts.events.LeadEvent;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.lead.domain.Lead;
import com.nivas.listing.ListingRef;
import com.nivas.messaging.OutboxRecorder;

/** BE3-04: what the seller's lead alerts carry, and to whom. */
class LeadEventsTest {

    private final OutboxRecorder outbox = mock(OutboxRecorder.class);
    private final LeadEvents events = new LeadEvents(outbox);
    private final UUID owner = UUID.randomUUID();

    @Test
    void aNewLeadAlertsTheSellerOnEveryChannelWithTheBuyersNameAndPhone() {
        Lead lead = lead("  Meera Iyer ", "+919812300001", "Is parking included?");

        events.created(lead);

        ArgumentCaptor<Object> payloads = ArgumentCaptor.forClass(Object.class);
        verify(outbox).record(eq(Topics.LEAD), anyString(), anyString(), anyLong(), payloads.capture());
        assertThat(payloads.getValue()).isInstanceOf(LeadEvent.class).asString()
                .doesNotContain("9812300001", "Meera");

        ArgumentCaptor<Object> requests = ArgumentCaptor.forClass(Object.class);
        verify(outbox, times(4)).record(eq(Topics.NOTIFICATION), anyString(), eq(lead.getId().toString()),
                anyLong(), requests.capture());
        assertThat(requests.getAllValues()).map(NotificationRequested.class::cast).satisfiesExactly(
                inApp -> assertThat(inApp.channel()).isEqualTo("IN_APP"),
                email -> assertThat(email.channel()).isEqualTo("EMAIL"),
                sms -> assertThat(sms.channel()).isEqualTo("SMS"),
                whatsApp -> assertThat(whatsApp.channel()).isEqualTo("WHATSAPP"));
        assertThat(requests.getAllValues()).map(NotificationRequested.class::cast)
                .extracting(NotificationRequested::dedupeKey)
                .containsExactly("lead:" + lead.getId() + ":owner", "lead:" + lead.getId() + ":owner:email",
                        "lead:" + lead.getId() + ":owner:sms", "lead:" + lead.getId() + ":owner:whatsapp");
        assertThat(requests.getAllValues()).map(NotificationRequested.class::cast).allSatisfy(request -> {
            assertThat(request.template()).isEqualTo("lead.new");
            assertThat(request.recipientId()).isEqualTo(owner);
            assertThat(request.address()).isNull();
            assertThat(request.params()).containsEntry("leadName", "Meera Iyer")
                    .containsEntry("leadPhone", "+919812300001")
                    .containsEntry("message", "Is parking included?")
                    .containsEntry("listingTitle", "2 BHK in Baner")
                    .containsEntry("url", "/dashboard/leads")
                    .doesNotContainKey("email");
        });
    }

    @Test
    void aRevealUsesItsOwnTemplateAndKeys() {
        Lead lead = lead("Kiran", "+919812300002", null);

        events.revealed(lead);

        ArgumentCaptor<Object> requests = ArgumentCaptor.forClass(Object.class);
        verify(outbox, times(4)).record(eq(Topics.NOTIFICATION), anyString(), anyString(), anyLong(),
                requests.capture());
        assertThat(requests.getAllValues()).map(NotificationRequested.class::cast)
                .extracting(NotificationRequested::template, NotificationRequested::dedupeKey)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("lead.contact_revealed", "lead:" + lead.getId() + ":revealed"),
                        org.assertj.core.groups.Tuple.tuple("lead.contact_revealed",
                                "lead:" + lead.getId() + ":revealed:email"),
                        org.assertj.core.groups.Tuple.tuple("lead.contact_revealed",
                                "lead:" + lead.getId() + ":revealed:sms"),
                        org.assertj.core.groups.Tuple.tuple("lead.contact_revealed",
                                "lead:" + lead.getId() + ":revealed:whatsapp"));
    }

    /** BE3-17: the signed-in seeker's receipt names the place, never the seller or the seller's title. */
    @Test
    void aSignedInSeekerGetsAReceiptInTheAppAndByEmail() {
        Lead lead = lead("Meera", "+919812300001", "Hello");
        when(lead.getListing().getLocalityName()).thenReturn("Baner");
        when(lead.getListing().getRef()).thenReturn("NVB4NER01");

        events.enquirySent(lead);

        ArgumentCaptor<Object> requests = ArgumentCaptor.forClass(Object.class);
        verify(outbox, times(2)).record(eq(Topics.NOTIFICATION), anyString(), eq(lead.getId().toString()),
                anyLong(), requests.capture());
        assertThat(requests.getAllValues()).map(NotificationRequested.class::cast)
                .extracting(NotificationRequested::channel, NotificationRequested::dedupeKey)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("IN_APP", "lead:" + lead.getId() + ":enquiry_sent"),
                        org.assertj.core.groups.Tuple.tuple("EMAIL", "lead:" + lead.getId() + ":enquiry_sent:email"));
        assertThat(requests.getAllValues()).map(NotificationRequested.class::cast).allSatisfy(request -> {
            assertThat(request.template()).isEqualTo("lead.enquiry_sent");
            assertThat(request.recipientId()).isEqualTo(lead.getSeekerId());
            assertThat(request.params()).containsEntry("listingTitle", "Home in Baner").containsEntry("city", "Pune")
                    .containsEntry("ref", "NVB4NER01").containsEntry("url", "/properties/NVB4NER01")
                    .doesNotContainKeys("leadName", "leadPhone", "message")
                    .doesNotContainValue("2 BHK in Baner").doesNotContainValue(owner.toString());
        });
    }

    @Test
    void anAnonymousEnquiryHasNoOneToSendAReceiptTo() {
        ListingRef listing = mock(ListingRef.class);
        Lead lead = new Lead(listing, null, "Meera", "m@example.test", "+919812300001", "Hi", null, null, "k");

        events.enquirySent(lead);

        org.mockito.Mockito.verifyNoInteractions(outbox);
    }

    @Test
    void aBuyerWithoutANameOrPhoneIsStillAnnounced() {
        Map<String, String> params = LeadEvents.sellerAlertParams(lead("  ", null, " "));

        assertThat(params).containsEntry("leadName", "A buyer").doesNotContainKeys("leadPhone", "message");
    }

    @Test
    void followUpRemindersCarryNoContactDetails() {
        Lead lead = lead("Meera", "+919812300001", "Hello");
        ReflectionTestUtils.setField(lead, "followUpAt", java.time.Instant.parse("2026-12-20T05:00:00Z"));

        events.followUpDue(lead);

        ArgumentCaptor<Object> request = ArgumentCaptor.forClass(Object.class);
        verify(outbox).record(eq(Topics.NOTIFICATION), anyString(), anyString(), anyLong(), request.capture());
        assertThat(((NotificationRequested) request.getValue()).params())
                .doesNotContainKeys("leadName", "leadPhone", "message");
    }

    private Lead lead(String name, String phone, String message) {
        ListingRef listing = mock(ListingRef.class);
        when(listing.getId()).thenReturn(UUID.randomUUID());
        when(listing.getOwnerId()).thenReturn(owner);
        when(listing.getTitle()).thenReturn("2 BHK in Baner");
        when(listing.getCity()).thenReturn("Pune");
        Lead lead = new Lead(listing, UUID.randomUUID(), name, null, phone, message, null, null, "k");
        ReflectionTestUtils.setField(lead, "id", UUID.randomUUID());
        return lead;
    }
}
