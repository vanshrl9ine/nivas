package com.nivas.lead;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.PageResponse;
import com.nivas.common.exception.BadRequestException;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.config.LeadProperties;
import com.nivas.lead.dto.LeadDtos.CreateLeadRequest;
import com.nivas.lead.dto.LeadDtos.LeadAcceptedResponse;
import com.nivas.lead.dto.LeadDtos.LeadCount;
import com.nivas.lead.dto.LeadDtos.LeadOtpRequest;
import com.nivas.lead.dto.LeadDtos.LeadResponse;
import com.nivas.lead.dto.LeadDtos.LeadStatusUpdate;
import com.nivas.lead.dto.LeadDtos.MyEnquiry;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;
import com.nivas.verify.LeadVerification;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Leads", description = "Enquiries against listings")
public class LeadController {

    private static final String RATE_LIMIT_BUCKET = "lead";
    static final int MAX_COUNT_IDS = 50;

    private final LeadService leadService;
    private final RateLimiter rateLimiter;
    private final LeadProperties properties;
    private final LeadVerification verification;

    public LeadController(LeadService leadService, RateLimiter rateLimiter, LeadProperties properties,
            LeadVerification verification) {
        this.leadService = leadService;
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.verification = verification;
    }

    /**
     * Open to anonymous callers — requiring an account to ask about a house would
     * cost far more enquiries than the spam it prevents. The defences are instead
     * a tight rate limit, an idempotency key, and natural-key dedupe (the same
     * person asking about the same listing within a day gets the existing lead).
     *
     * <p>A repeat inside the dedupe window is added to the existing lead as a note
     * and answers 200 {@code deduplicated:true} (BE3-05, §3.6); it only ever
     * reaches the lead the same enquirer already made, so it reveals nothing new.
     * When F-28 is active an anonymous enquiry also needs a code or a
     * verification token (BE3-13).
     */
    @PostMapping("/properties/{propertyId}/leads")
    @Operation(summary = "Submit an enquiry about a listing")
    public ResponseEntity<LeadAcceptedResponse> create(@PathVariable UUID propertyId,
            @Valid @RequestBody CreateLeadRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @CurrentUser AppUserPrincipal principal,
            HttpServletRequest httpRequest) {

        // BE3-05: the budget is taken only when a new lead is about to be written,
        // after the listing is known to exist: a replay, a repeat enquiry or an
        // unknown listing costs nothing.
        LeadProperties.Rule rule = properties.rateLimit();
        String subject = RateLimitSubject.of(principal, httpRequest);
        LeadService.Accepted accepted = leadService.create(propertyId, request, principal,
                normalise(idempotencyKey),
                () -> rateLimiter.consume(RATE_LIMIT_BUCKET, subject, rule.permits(), rule.window()),
                () -> verification.check(request.phone(), request.otpCode(), request.verificationToken(),
                        principal == null ? null : principal.getId()));
        // §3.6: a repeat inside the dedupe window answers 200 {"id","deduplicated":true}.
        return ResponseEntity.status(accepted.deduplicated() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(LeadAcceptedResponse.from(accepted));
    }

    /** F-28 (BE3-13): texts a LEAD_CONTACT code to the enquirer before their first anonymous enquiry. */
    @PostMapping("/properties/{propertyId}/leads/otp")
    @Operation(summary = "Text a code to the enquirer's phone (verified enquiries)")
    public ResponseEntity<Map<String, Long>> requestCode(@PathVariable UUID propertyId,
            @Valid @RequestBody LeadOtpRequest request, HttpServletRequest httpRequest) {
        long resendAfter = verification.requestCode(request.phone(), "ip:" + RateLimitSubject.clientIp(httpRequest));
        return ResponseEntity.accepted().body(Map.of("resendAfterSeconds", resendAfter));
    }

    @GetMapping("/leads/counts")
    @Operation(summary = "Lead totals and NEW counts for the caller's listings (at most 50 ids)")
    public ResponseEntity<Map<UUID, LeadCount>> counts(@CurrentUser AppUserPrincipal principal,
            @RequestParam("propertyIds") List<UUID> propertyIds) {
        if (propertyIds.size() > MAX_COUNT_IDS) {
            throw new BadRequestException("At most " + MAX_COUNT_IDS + " propertyIds per request");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(leadService.counts(principal.getId(), new java.util.LinkedHashSet<>(propertyIds)));
    }

    @GetMapping("/properties/{propertyId}/leads")
    @Operation(summary = "Enquiries for one listing (owner or admin only)")
    public PageResponse<LeadResponse> listForProperty(@PathVariable UUID propertyId,
            @CurrentUser AppUserPrincipal principal,
            @PageableDefault(size = 20) Pageable pageable) {
        return leadService.listForProperty(propertyId, principal, pageable);
    }

    @GetMapping("/leads")
    @Operation(summary = "Every enquiry across the caller's listings")
    public PageResponse<LeadResponse> inbox(@CurrentUser AppUserPrincipal principal,
            @PageableDefault(size = 20) Pageable pageable) {
        return leadService.listForOwner(principal.getId(), pageable);
    }

    @GetMapping("/me/enquiries")
    @Operation(summary = "Enquiries and contact reveals the caller made, newest first")
    public ResponseEntity<List<MyEnquiry>> sent(@CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(leadService.myEnquiries(principal.getId()));
    }

    @PatchMapping("/leads/{leadId}")
    @Operation(summary = "Move an enquiry through the funnel")
    public LeadResponse updateStatus(@PathVariable UUID leadId,
            @Valid @RequestBody LeadStatusUpdate request,
            @CurrentUser AppUserPrincipal principal) {
        return leadService.updateStatus(leadId, request.status(), principal);
    }

    /** The column is 80 characters; a longer header is truncated rather than rejected. */
    private static String normalise(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String trimmed = idempotencyKey.trim();
        return trimmed.length() > 80 ? trimmed.substring(0, 80) : trimmed;
    }
}
