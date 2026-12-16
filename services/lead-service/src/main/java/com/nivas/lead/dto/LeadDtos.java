package com.nivas.lead.dto;

import java.time.Instant;
import java.util.UUID;

import com.nivas.lead.domain.Lead;
import com.nivas.lead.domain.LeadNote;
import com.nivas.lead.domain.LeadStatus;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class LeadDtos {

    private LeadDtos() {
    }

    public record CreateLeadRequest(
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "^\\+?[0-9]{7,15}$",
                    message = "Phone must be 7-15 digits, optionally starting with +") String phone,
            @Size(max = 1000) String message,
            @Size(max = 32) String source,
            // Checked by PromotionTokens (400 invalid_parameter over 512 characters).
            String promotionToken,
            // F-28 (BE3-13): the code texted by POST /properties/{id}/leads/otp, or the token an earlier
            // verified enquiry returned.
            @Size(max = 12) String otpCode,
            @Size(max = 1024) String verificationToken) {

        /** Without a promotion token, as callers built it before BE3-09. */
        public CreateLeadRequest(String name, String email, String phone, String message, String source) {
            this(name, email, phone, message, source, null, null, null);
        }

        public CreateLeadRequest(String name, String email, String phone, String message, String source,
                String promotionToken) {
            this(name, email, phone, message, source, promotionToken, null, null);
        }
    }

    /** {@code POST /properties/{id}/leads/otp} body. */
    public record LeadOtpRequest(@NotBlank @Pattern(regexp = "^\\+?[0-9]{7,15}$",
            message = "Phone must be 7-15 digits, optionally starting with +") String phone) {
    }

    public record LeadStatusUpdate(@NotNull LeadStatus status) {
    }

    /** {@code followUpAt: null} clears the reminder. */
    public record FollowUpRequest(Instant followUpAt) {
    }

    public record CreateNoteRequest(@NotBlank @Size(max = 2000) String body) {
    }

    /**
     * Field names kept from the monolith ({@code propertyId}, {@code propertyTitle})
     * so existing clients keep working; the CRM fields are additions.
     */
    public record LeadResponse(
            UUID id,
            UUID propertyId,
            String propertyTitle,
            String name,
            String email,
            String phone,
            String message,
            LeadStatus status,
            /** {@code ENQUIRY} or {@code CONTACT_REVEAL} (BE3-09). */
            String source,
            boolean phoneVerified,
            Instant createdAt,
            Instant firstRespondedAt,
            Instant followUpAt) {

        public static LeadResponse from(Lead lead) {
            return new LeadResponse(
                    lead.getId(),
                    lead.getListing().getId(),
                    lead.getListing().getTitle(),
                    lead.getName(),
                    lead.getEmail(),
                    lead.getPhone(),
                    lead.getMessage(),
                    lead.getStatus(),
                    lead.getSource().name(),
                    lead.isPhoneVerified(),
                    lead.getCreatedAt(),
                    lead.getFirstRespondedAt(),
                    lead.getFollowUpAt());
        }
    }

    /**
     * §3.6 {@code GET /me/enquiries} item (BE3-14): an enquiry or reveal as its
     * sender sees it. Leaves out the seller's CRM fields (status, follow-up,
     * notes): marking a lead spam or lost is the seller's private bookkeeping.
     * {@code revealedPhone} only on the caller's own reveals, and only while the
     * seller's number is still their verified phone (DEC-64).
     */
    public record MyEnquiry(UUID id, String type, Instant createdAt, String message, MyEnquiryListing listing,
            String revealedPhone) {
    }

    public record MyEnquiryListing(UUID id, String ref, String slug, String title, boolean live, String city,
            String localityName, java.math.BigDecimal price, String coverImageUrl) {

        public static MyEnquiryListing from(com.nivas.listing.ListingRef l) {
            return new MyEnquiryListing(l.getId(), l.getRef(), l.getSlug(), l.getTitle(), l.isLive(), l.getCity(),
                    l.getLocalityName(), l.getPrice(), l.getCoverImageUrl());
        }
    }

    /**
     * What the enquirer gets back — deliberately no owner contact details.
     * §3.6: {@code deduplicated} is present (true) only when a repeat enquiry was added to an earlier lead.
     */
    public record LeadAcceptedResponse(UUID id, LeadStatus status, Instant createdAt,
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean deduplicated,
            @com.fasterxml.jackson.annotation.JsonInclude(
                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String verificationToken) {

        public static LeadAcceptedResponse from(Lead lead) {
            return new LeadAcceptedResponse(lead.getId(), lead.getStatus(), lead.getCreatedAt(), null, null);
        }

        public static LeadAcceptedResponse from(com.nivas.lead.LeadService.Accepted accepted) {
            Lead lead = accepted.lead();
            return new LeadAcceptedResponse(lead.getId(), lead.getStatus(), lead.getCreatedAt(),
                    accepted.deduplicated() ? Boolean.TRUE : null, accepted.verificationToken());
        }
    }

    /** {@code fromEnquirer}: a repeat enquiry's message (BE3-05) rather than the seller's own note. */
    public record NoteResponse(UUID id, UUID leadId, String body, Instant createdAt, boolean fromEnquirer) {

        public static NoteResponse from(LeadNote note) {
            return new NoteResponse(note.getId(), note.getLeadId(), note.getBody(), note.getCreatedAt(),
                    note.isFromEnquirer());
        }
    }

    /** §3.6 {@code GET /leads/counts}: per listing, all leads and the NEW ones. */
    public record LeadCount(long total, @com.fasterxml.jackson.annotation.JsonProperty("new") long fresh) {
    }
}
