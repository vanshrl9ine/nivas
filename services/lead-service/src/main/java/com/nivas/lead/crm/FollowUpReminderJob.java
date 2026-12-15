package com.nivas.lead.crm;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.config.LeadProperties;
import com.nivas.lead.LeadEvents;
import com.nivas.lead.LeadRepository;
import com.nivas.lead.domain.Lead;

/**
 * Sends one reminder per due follow-up.
 *
 * <p>"Once" holds because marking the lead notified and recording the
 * notification in the outbox are one transaction: either both commit or the next
 * run tries again. Rows are claimed with {@code SKIP LOCKED}, so running several
 * instances neither double-sends nor blocks. The notification's dedupe key is a
 * second line of defence in notification-service.
 */
@Component
public class FollowUpReminderJob {

    private static final Logger log = LoggerFactory.getLogger(FollowUpReminderJob.class);

    private final LeadRepository leads;
    private final LeadEvents events;
    private final TransactionTemplate transactions;
    private final LeadProperties properties;
    private final Clock clock;

    public FollowUpReminderJob(LeadRepository leads, LeadEvents events, TransactionTemplate transactions,
            LeadProperties properties, Clock clock) {
        this.leads = leads;
        this.events = events;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${nivas.lead.follow-up-scan-interval:PT1M}",
            initialDelayString = "${nivas.lead.follow-up-scan-interval:PT1M}")
    public void run() {
        int sent;
        int total = 0;
        // Batches in separate transactions, so a large backlog never becomes one
        // huge lock-holding transaction.
        do {
            sent = transactions.execute(status -> sendBatch(clock.instant()));
            total += sent;
        } while (sent == properties.followUpBatchSize());
        if (total > 0) {
            log.info("Sent {} follow-up reminders", total);
        }
    }

    int sendBatch(Instant now) {
        List<UUID> ids = leads.claimDueReminders(now, properties.followUpBatchSize());
        if (ids.isEmpty()) {
            return 0;
        }
        for (Lead lead : leads.findAllWithListing(ids)) {
            events.followUpDue(lead);
            lead.followUpNotified(now);
        }
        return ids.size();
    }
}
