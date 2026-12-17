package com.nivas.lead.crm;

import java.io.IOException;
import java.io.Writer;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.common.PageResponse;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.config.LeadProperties;
import com.nivas.lead.LeadAccess;
import com.nivas.lead.LeadEvents;
import com.nivas.lead.LeadNoteRepository;
import com.nivas.lead.LeadRepository;
import com.nivas.lead.domain.Lead;
import com.nivas.lead.domain.LeadNote;
import com.nivas.lead.dto.LeadDtos.LeadResponse;
import com.nivas.lead.dto.LeadDtos.NoteResponse;
import com.nivas.security.AppUserPrincipal;

/**
 * The seller's working tools on top of the inbox: notes, follow-up reminders,
 * response-time stats and export.
 */
@Service
public class LeadCrmService {

    static final int EXPORT_PAGE_SIZE = 500;
    /** Far enough to cover any real plan, near enough to catch a mistyped year. */
    static final java.time.Duration MAX_FOLLOW_UP_AHEAD = java.time.Duration.ofDays(366);
    private static final java.time.Duration FOLLOW_UP_GRACE = java.time.Duration.ofMinutes(5);

    private final LeadRepository leads;
    private final LeadNoteRepository notes;
    private final LeadEvents events;
    private final LeadProperties properties;
    private final Clock clock;

    public LeadCrmService(LeadRepository leads, LeadNoteRepository notes, LeadEvents events,
            LeadProperties properties, Clock clock) {
        this.leads = leads;
        this.notes = notes;
        this.events = events;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * A note is the owner working the lead, so the first one counts as a response
     * just like moving it out of NEW. That changes {@code firstRespondedAt}, which
     * analytics reads, hence the event.
     */
    @Transactional
    public NoteResponse addNote(UUID leadId, String body, AppUserPrincipal principal) {
        Lead lead = ownedLead(leadId, principal);
        LeadNote note = notes.saveAndFlush(new LeadNote(lead.getId(), principal.getId(), body.strip()));
        if (lead.markResponded(clock.instant())) {
            events.updated(leads.saveAndFlush(lead));
        }
        return NoteResponse.from(note);
    }

    @Transactional(readOnly = true)
    public List<NoteResponse> notes(UUID leadId, AppUserPrincipal principal) {
        ownedLead(leadId, principal);
        return notes.findByLeadIdOrderByCreatedAtDesc(leadId).stream().map(NoteResponse::from).toList();
    }

    /** Setting a reminder is planning, not responding, so it does not touch firstRespondedAt. */
    @Transactional
    public LeadResponse scheduleFollowUp(UUID leadId, Instant at, AppUserPrincipal principal) {
        Lead lead = ownedLead(leadId, principal);
        if (at != null && at.isAfter(clock.instant().plus(MAX_FOLLOW_UP_AHEAD))) {
            throw new BadRequestException("A follow-up can be at most a year ahead");
        }
        // A moment ago is allowed: "remind me now" is a legitimate ask, sent with
        // the client's clock, and the job picks it up on its next run. A date
        // further back is a mistake that would only ever show as overdue.
        if (at != null && at.isBefore(clock.instant().minus(FOLLOW_UP_GRACE))) {
            throw new BadRequestException("A follow-up cannot be in the past");
        }
        lead.scheduleFollowUp(at);
        return LeadResponse.from(leads.saveAndFlush(lead));
    }

    @Transactional(readOnly = true)
    public PageResponse<LeadResponse> followUps(UUID ownerId, boolean dueOnly, Pageable pageable) {
        Page<Lead> page = dueOnly
                ? leads.findDueFollowUps(ownerId, clock.instant(), pageable)
                : leads.findFollowUps(ownerId, pageable);
        return PageResponse.from(page, LeadResponse::from);
    }

    @Transactional(readOnly = true)
    public LeadStats stats(UUID ownerId) {
        Instant since = clock.instant().minus(properties.statsWindow());
        return LeadStats.compute(leads.statsRows(ownerId, since), properties.statsWindow());
    }

    static final List<String> EXPORT_HEADER = List.of("lead_id", "listing_id", "listing_title", "name", "email",
            "phone", "message", "status", "source", "created_at", "first_responded_at", "follow_up_at");

    /**
     * Streams the owner's leads page by page, so a large inbox is never held in
     * memory at once. Pages are read in separate short transactions; a lead
     * arriving mid-export may shift a row between pages, which is acceptable for
     * a spreadsheet snapshot and far better than one long-running transaction.
     */
    public void exportCsv(UUID ownerId, Writer out) throws IOException {
        out.write(Csv.row(EXPORT_HEADER));
        int page = 0;
        Page<Lead> batch;
        do {
            batch = leads.findByOwnerId(ownerId, PageRequest.of(page++, EXPORT_PAGE_SIZE));
            for (Lead lead : batch) {
                out.write(Csv.row(exportRow(lead)));
            }
            out.flush();
        } while (batch.hasNext());
    }

    static List<Object> exportRow(Lead lead) {
        return java.util.Arrays.asList(lead.getId(), lead.getListing().getId(), lead.getListing().getTitle(),
                lead.getName(), lead.getEmail(), exportPhone(lead.getPhone()), lead.getMessage(), lead.getStatus(),
                lead.getSource(), lead.getCreatedAt(), lead.getFirstRespondedAt(), lead.getFollowUpAt());
    }

    /**
     * An Indian mobile as an enquirer types it: ten digits from 6 to 9, after
     * nothing, {@code 91} or {@code +91}. A leading {@code 0} is not taken: with
     * it, {@code 080 4123 4567} (a Bengaluru landline) would read as a mobile.
     */
    private static final java.util.regex.Pattern INDIAN_MOBILE = java.util.regex.Pattern
            .compile("(?:\\+?91)?([6-9][0-9]{4})([0-9]{5})");

    /**
     * PM-SELLER-07: one format for every lead phone, the one the web CRM shows,
     * {@code +91 98765 00011}, whether the enquirer typed {@code 9876500011},
     * {@code 919876500011} or {@code +919876500011}. Anything else (a landline,
     * a foreign number) is left as typed. {@link Csv#cell} still prefixes the
     * leading {@code +} with a quote, so a spreadsheet reads it as text rather
     * than as a formula.
     */
    static String exportPhone(String stored) {
        if (stored == null || stored.isBlank()) {
            return stored;
        }
        String compact = stored.replaceAll("[\\s().-]", "");
        java.util.regex.Matcher mobile = INDIAN_MOBILE.matcher(compact);
        return mobile.matches() ? "+91 " + mobile.group(1) + " " + mobile.group(2) : stored.strip();
    }

    private Lead ownedLead(UUID leadId, AppUserPrincipal principal) {
        Lead lead = leads.findWithListing(leadId).orElseThrow(() -> NotFoundException.of("Lead", leadId));
        LeadAccess.requireOwner(lead.getListing(), principal);
        return lead;
    }
}
