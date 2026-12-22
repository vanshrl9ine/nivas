package com.nivas.lead;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.IntSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.config.LeadProperties;
import com.nivas.contact.ContactReveals;

/**
 * Deletes enquiries (with their notes) and records of numbers shown once they
 * are older than {@code nivas.lead.retention}, as the privacy policy promises.
 *
 * <p>Safe on every instance at once: each batch takes its rows with
 * {@code SKIP LOCKED}, so two runs share the work and neither waits for a
 * seller editing a lead. A row skipped that way goes on the next run.
 */
@Component
public class LeadRetentionJob {

    static final int BATCH_SIZE = 500;

    private static final Logger log = LoggerFactory.getLogger(LeadRetentionJob.class);

    private final LeadRepository leads;
    private final ContactReveals reveals;
    private final TransactionTemplate transactions;
    private final LeadProperties properties;
    private final Clock clock;

    public LeadRetentionJob(LeadRepository leads, ContactReveals reveals, TransactionTemplate transactions,
            LeadProperties properties, Clock clock) {
        this.leads = leads;
        this.reveals = reveals;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(cron = "${nivas.lead.retention-cron:0 40 3 * * *}", zone = "Asia/Kolkata")
    public void run() {
        Instant cutoff = clock.instant().atZone(ZoneOffset.UTC).minus(properties.retention()).toInstant();
        int revealed = inBatches(() -> reveals.deleteRevealedBefore(cutoff, BATCH_SIZE));
        int enquiries = inBatches(() -> leads.deleteCreatedBefore(cutoff, BATCH_SIZE));
        if (revealed + enquiries > 0) {
            log.info("Deleted {} leads and {} contact reveals from before {}", enquiries, revealed, cutoff);
        }
    }

    /** One short transaction per batch, so a large backlog never holds its locks for long. */
    private int inBatches(IntSupplier batch) {
        int total = 0;
        int deleted;
        do {
            deleted = transactions.execute(status -> batch.getAsInt());
            total += deleted;
        } while (deleted == BATCH_SIZE);
        return total;
    }
}
