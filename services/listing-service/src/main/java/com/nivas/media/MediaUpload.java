package com.nivas.media;

import java.time.Instant;
import java.util.UUID;

/** A row of {@code media_uploads}. */
public record MediaUpload(UUID id, UUID ownerId, String status, String reason, String contentType, long sizeBytes,
        Integer width, Integer height, UUID attachedPropertyId, Instant createdAt) {

    public static final String PENDING = "PENDING";
    public static final String QUEUED = "QUEUED";
    public static final String PROCESSING = "PROCESSING";
    public static final String READY = "READY";
    public static final String REJECTED = "REJECTED";
    public static final String DELETED = "DELETED";

    /** Where the browser puts the original: private, per owner. */
    public String uploadKey() {
        return uploadKey(ownerId, id);
    }

    public static String uploadKey(UUID ownerId, UUID id) {
        return "incoming/" + ownerId + "/" + id;
    }

    /** A derivative's key in the public bucket, e.g. {@code m/{id}/1600.jpg}. */
    public static String publicKey(UUID id, String name) {
        return "m/" + id + "/" + name;
    }
}
