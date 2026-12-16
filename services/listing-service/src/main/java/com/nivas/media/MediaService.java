package com.nivas.media;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.common.ratelimit.RateLimiter;

/** Upload requests, confirmation and status (§3.13, BE1-14). */
@Service
public class MediaService {

    static final Duration PRESIGN_EXPIRY = Duration.ofMinutes(5);
    static final int UPLOADS_PER_HOUR = 60;
    static final int MAX_UNATTACHED = 300;

    private static final Logger log = LoggerFactory.getLogger(MediaService.class);

    public record Config(boolean enabled, long maxBytes, int minWidth, int minHeight, int maxPerListing,
            java.util.List<String> types) {
    }

    public record UploadTicket(UUID uploadId, Upload upload, Instant expiresAt) {
    }

    public record Upload(String method, String url, Map<String, String> headers) {
    }

    public record Status(String status, String reason, Integer width, Integer height, Image image) {
    }

    public record Image(String url, Map<String, String> srcset, String og) {
    }

    private final MediaProperties properties;
    private final ObjectProvider<MediaStorage> storage;
    private final MediaUploads uploads;
    private final RateLimiter rateLimiter;
    private final Clock clock;

    public MediaService(MediaProperties properties, ObjectProvider<MediaStorage> storage, MediaUploads uploads,
            RateLimiter rateLimiter, Clock clock) {
        this.properties = properties;
        this.storage = storage;
        this.uploads = uploads;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
    }

    public Config config() {
        return new Config(enabled(), MediaProperties.MAX_BYTES, MediaProperties.MIN_WIDTH,
                MediaProperties.MIN_HEIGHT, MediaProperties.MAX_PER_LISTING, MediaProperties.TYPES);
    }

    @Transactional
    public UploadTicket request(UUID ownerId, String contentType, long sizeBytes) {
        MediaStorage store = store();
        String type = contentType == null ? "" : contentType.trim().toLowerCase(Locale.ROOT);
        if (!MediaProperties.TYPES.contains(type)) {
            throw new MediaProblems.UnsupportedType(type.contains("heic") || type.contains("heif")
                    ? "iPhone HEIC photos are not supported yet. Choose \"Most Compatible\" in Camera settings, "
                            + "or upload a JPEG, PNG or WebP."
                    : "Upload a JPEG, PNG or WebP photo");
        }
        if (sizeBytes > MediaProperties.MAX_BYTES) {
            throw new MediaProblems.FileTooLarge();
        }
        if (sizeBytes < 1) {
            throw new com.nivas.place.PlaceProblems.InvalidParameter("sizeBytes must be positive");
        }
        RateLimiter.Decision decision = rateLimiter.tryConsume("media-uploads", "u:" + ownerId, UPLOADS_PER_HOUR,
                Duration.ofHours(1));
        if (!decision.allowed()) {
            throw new MediaProblems.UploadQuota("You can upload 60 photos an hour. Try again later.",
                    decision.retryAfter());
        }
        if (uploads.unattached(ownerId) >= MAX_UNATTACHED) {
            throw new MediaProblems.UploadQuota(
                    "You have 300 photos not on any listing yet. Add them to a listing first.", Duration.ofHours(1));
        }
        Instant now = clock.instant();
        UUID id = uploads.insert(ownerId, type, sizeBytes, now);
        MediaStorage.PresignedPut put = store.presignUpload(MediaUpload.uploadKey(ownerId, id), type, sizeBytes,
                PRESIGN_EXPIRY);
        // The URL is a credential for that one object: only its key is logged.
        log.debug("Upload {} requested: key {}", id, MediaUpload.uploadKey(ownerId, id));
        return new UploadTicket(id, new Upload("PUT", put.url().toString(), Map.of("Content-Type", type)),
                now.plus(PRESIGN_EXPIRY));
    }

    /** The browser says the PUT is done: check it is there in full, then queue it. */
    @Transactional
    public String complete(UUID ownerId, UUID id) {
        MediaStorage store = store();
        MediaUpload upload = owned(ownerId, id);
        if (!MediaUpload.PENDING.equals(upload.status())) {
            return upload.status(); // a repeated call changes nothing
        }
        Optional<Long> size = store.uploadedSize(upload.uploadKey());
        // The signed PUT binds the declared length, so S3 itself refuses any other
        // size. A store that does not enforce it may hold fewer bytes: that is
        // still within the declared (and so the 10 MB) limit, and the worker
        // judges the bytes. More than declared is never accepted.
        if (size.isEmpty() || size.get() <= 0 || size.get() > upload.sizeBytes()) {
            throw new MediaProblems.UploadMissing();
        }
        uploads.queue(id, clock.instant());
        return MediaUpload.QUEUED;
    }

    @Transactional(readOnly = true)
    public Status status(UUID ownerId, UUID id) {
        MediaUpload upload = owned(ownerId, id);
        boolean ready = MediaUpload.READY.equals(upload.status());
        return new Status(upload.status(), upload.reason(), upload.width(), upload.height(),
                ready ? image(upload.id()) : null);
    }

    /** The public URLs of a ready upload. */
    public Image image(UUID id) {
        Map<String, String> srcset = new LinkedHashMap<>();
        for (int width : ImageProcessor.WIDTHS) {
            srcset.put(String.valueOf(width), properties.publicUrl(MediaUpload.publicKey(id, width + ".jpg")));
        }
        return new Image(srcset.get("1600"), srcset, properties.publicUrl(MediaUpload.publicKey(id, "og.jpg")));
    }

    private MediaUpload owned(UUID ownerId, UUID id) {
        // Someone else's upload is "not found", so ids cannot be probed.
        return uploads.find(id).filter(upload -> upload.ownerId().equals(ownerId))
                .orElseThrow(MediaProblems.UploadNotFound::new);
    }

    private boolean enabled() {
        return properties.uploadsEnabled() && storage.getIfAvailable() != null;
    }

    private MediaStorage store() {
        MediaStorage store = properties.uploadsEnabled() ? storage.getIfAvailable() : null;
        if (store == null) {
            throw new MediaProblems.UploadsDisabled();
        }
        return store;
    }
}
