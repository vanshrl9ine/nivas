package com.nivas.media;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes confirmed uploads (§A5.4 step 4). Every instance polls; a claim is
 * an {@code UPDATE … FOR UPDATE SKIP LOCKED}, so instances never take the same
 * row, and a claim left by a crashed instance is taken over after
 * {@link #STALE_CLAIM}. Each instance runs at most
 * {@code nivas.media.worker.threads} images at once, which bounds memory.
 */
@Component
@ConditionalOnProperty(name = "nivas.media.uploads-enabled", havingValue = "true")
public class MediaWorker implements DisposableBean {

    static final Duration STALE_CLAIM = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 3;

    private static final Logger log = LoggerFactory.getLogger(MediaWorker.class);

    private final MediaStorage storage;
    private final MediaUploads uploads;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final ExecutorService pool;
    private final Semaphore slots;

    public MediaWorker(MediaStorage storage, MediaUploads uploads, TransactionTemplate transactions, Clock clock,
            MediaProperties properties) {
        this.storage = storage;
        this.uploads = uploads;
        this.transactions = transactions;
        this.clock = clock;
        int threads = Math.max(1, properties.worker().threads());
        this.pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("media-worker-", 0).factory());
        this.slots = new Semaphore(threads);
    }

    @Scheduled(fixedDelayString = "${nivas.media.worker.poll-interval:PT2S}")
    public void poll() {
        int free = slots.availablePermits();
        if (free == 0) {
            return;
        }
        Instant now = clock.instant();
        List<MediaUpload> claimed = transactions.execute(status -> uploads.claim(free, now, now.minus(STALE_CLAIM)));
        if (claimed == null) {
            return;
        }
        for (MediaUpload upload : claimed) {
            slots.acquireUninterruptibly();
            pool.execute(() -> {
                try {
                    process(upload);
                } finally {
                    slots.release();
                }
            });
        }
    }

    /** One upload, start to finish. Public for tests that drive it without the scheduler. */
    public void process(MediaUpload upload) {
        try {
            Optional<byte[]> original = storage.readUpload(upload.uploadKey(), MediaProperties.MAX_BYTES);
            if (original.isEmpty()) {
                finish(upload, new ImageProcessor.Rejected("corrupt"));
                return;
            }
            ImageProcessor.Outcome outcome = ImageProcessor.process(original.get());
            if (outcome instanceof ImageProcessor.Ready ready) {
                for (Map.Entry<String, byte[]> file : ready.files().entrySet()) {
                    storage.putPublic(MediaUpload.publicKey(upload.id(), file.getKey()), file.getValue(),
                            "image/jpeg");
                }
            }
            finish(upload, outcome);
        } catch (RuntimeException e) {
            // Storage trouble: leave the claim to go stale and retry, up to a limit.
            log.warn("Processing upload {} failed: {}", upload.id(), e.getClass().getSimpleName());
            if (uploads.attempts(upload.id()) >= MAX_ATTEMPTS) {
                transactions.executeWithoutResult(
                        status -> uploads.reject(upload.id(), "corrupt", clock.instant()));
            }
        }
    }

    private void finish(MediaUpload upload, ImageProcessor.Outcome outcome) {
        // The original is never kept, whatever became of it: only re-encoded bytes are served.
        storage.deleteUpload(upload.uploadKey());
        Instant now = clock.instant();
        if (outcome instanceof ImageProcessor.Ready ready) {
            transactions.executeWithoutResult(
                    status -> uploads.ready(upload.id(), ready.width(), ready.height(), ready.dhash(), now));
            log.info("Upload {} is ready ({}x{})", upload.id(), ready.width(), ready.height());
        } else if (outcome instanceof ImageProcessor.Rejected rejected) {
            transactions.executeWithoutResult(status -> uploads.reject(upload.id(), rejected.reason(), now));
            log.info("Upload {} rejected: {}", upload.id(), rejected.reason());
        }
    }

    @Override
    public void destroy() {
        pool.shutdownNow();
    }
}
