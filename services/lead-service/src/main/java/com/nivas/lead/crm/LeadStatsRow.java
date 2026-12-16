package com.nivas.lead.crm;

import java.time.Instant;

import com.nivas.lead.domain.LeadStatus;

/**
 * The three columns {@link LeadStats} needs per lead. Top-level rather than nested
 * so the JPQL constructor expression can name it without binary-name games.
 */
public record LeadStatsRow(LeadStatus status, Instant createdAt, Instant firstRespondedAt) {
}
