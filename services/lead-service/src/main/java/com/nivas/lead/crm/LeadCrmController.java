package com.nivas.lead.crm;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.PageResponse;
import com.nivas.lead.dto.LeadDtos.CreateNoteRequest;
import com.nivas.lead.dto.LeadDtos.FollowUpRequest;
import com.nivas.lead.dto.LeadDtos.LeadResponse;
import com.nivas.lead.dto.LeadDtos.NoteResponse;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

/**
 * Seller CRM endpoints. All require a token (the default in the shared security
 * chain) and act on the caller's own listings only.
 */
@RestController
@RequestMapping("/api/v1/leads")
@Tag(name = "Lead CRM", description = "Notes, follow-ups, response time and export for sellers")
public class LeadCrmController {

    private final LeadCrmService crm;

    public LeadCrmController(LeadCrmService crm) {
        this.crm = crm;
    }

    @PostMapping("/{leadId}/notes")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a private note to an enquiry")
    public NoteResponse addNote(@PathVariable UUID leadId, @Valid @RequestBody CreateNoteRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return crm.addNote(leadId, request.body(), principal);
    }

    @GetMapping("/{leadId}/notes")
    @Operation(summary = "Notes on an enquiry, newest first")
    public List<NoteResponse> notes(@PathVariable UUID leadId, @CurrentUser AppUserPrincipal principal) {
        return crm.notes(leadId, principal);
    }

    @PutMapping("/{leadId}/follow-up")
    @Operation(summary = "Set or clear (followUpAt: null) the follow-up reminder")
    public LeadResponse followUp(@PathVariable UUID leadId, @RequestBody FollowUpRequest request,
            @CurrentUser AppUserPrincipal principal) {
        return crm.scheduleFollowUp(leadId, request.followUpAt(), principal);
    }

    @GetMapping("/follow-ups")
    @Operation(summary = "The caller's follow-ups; due=true for only those whose time has come")
    public PageResponse<LeadResponse> followUps(@RequestParam(defaultValue = "false") boolean due,
            @CurrentUser AppUserPrincipal principal, @PageableDefault(size = 20) Pageable pageable) {
        return crm.followUps(principal.getId(), due, pageable);
    }

    @GetMapping("/stats")
    @Operation(summary = "Enquiry count, response rate and median first-response time")
    public LeadStats stats(@CurrentUser AppUserPrincipal principal) {
        return crm.stats(principal.getId());
    }

    @GetMapping("/export.csv")
    @Operation(summary = "Every enquiry across the caller's listings, as CSV")
    public void export(@CurrentUser AppUserPrincipal principal, HttpServletResponse response) throws IOException {
        response.setContentType("text/csv; charset=UTF-8");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"leads-" + LocalDate.now(ZoneOffset.UTC) + ".csv\"");
        // The file holds buyers' phone numbers and emails: never cache it anywhere.
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        Writer out = new OutputStreamWriter(response.getOutputStream(), StandardCharsets.UTF_8);
        crm.exportCsv(principal.getId(), out);
        out.flush();
    }
}
