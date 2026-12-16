package com.nivas.media;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


/**
 * Deletes photos nobody uses (§A5.4 step 6): uploads never put on a listing
 * after {@code NIVAS_MEDIA_ORPHAN_TTL}, and photos taken off a listing after
 * {@link #DETACHED_GRACE}, once CDN copies have expired. The row is marked
 * first, so a photo cannot be attached while its files are being deleted.
 */
@Component
@ConditionalOnProperty(name = "nivas.media.uploads-enabled", havingValue = "true")
public class MediaCleanup {

    static final Duration DETACHED_GRACE = Duration.ofDays(7);
    static final int BATCH = 500;

    private static final Logger log = LoggerFactory.getLogger(MediaCleanup.class);

    private final MediaStorage storage;
    private final MediaUploads uploads;
    private final MediaProperties properties;
    private final Clock clock;

    public MediaCleanup(MediaStorage storage, MediaUploads uploads, MediaProperties properties, Clock clock) {
        this.storage = storage;
        this.uploads = uploads;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return how many uploads were removed */
    @Scheduled(fixedDelayString = "${nivas.media.worker.cleanup-interval:PT1H}",
            initialDelayString = "${nivas.media.worker.cleanup-interval:PT1H}")
    public int run() {
        Instant now = clock.instant();
        int removed = 0;
        for (MediaUpload upload : uploads.expired(now.minus(properties.orphanTtl()), now.minus(DETACHED_GRACE),
                BATCH)) {
            if (!uploads.markDeleted(upload.id(), now)) {
                continue; // attached since the scan
            }
            try {
                storage.deleteUpload(upload.uploadKey());
                for (int width : ImageProcessor.WIDTHS) {
                    storage.deletePublic(MediaUpload.publicKey(upload.id(), width + ".jpg"));
                }
                storage.deletePublic(MediaUpload.publicKey(upload.id(), "og.jpg"));
                removed++;
            } catch (RuntimeException e) {
                // The 7-day lifecycle rule on the uploads bucket is the backstop for originals.
                log.warn("Could not delete the files of upload {}: {}", upload.id(), e.getClass().getSimpleName());
            }
        }
        if (removed > 0) {
            log.info("Removed {} unused photo(s)", removed);
        }
        return removed;
    }
}
