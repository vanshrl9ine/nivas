package com.nivas.media;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/** The two buckets photo uploads use (§A5.4), behind an interface so tests and stores can differ. */
public interface MediaStorage {

    /** A presigned PUT bound to the key, content type and length. */
    record PresignedPut(URI url, String contentType) {
    }

    PresignedPut presignUpload(String key, String contentType, long contentLength, Duration expiry);

    /** The size of an object in the uploads bucket, if it exists. */
    Optional<Long> uploadedSize(String key);

    /** Reads at most {@code maxBytes} of an uploaded original; empty if missing or larger. */
    Optional<byte[]> readUpload(String key, long maxBytes);

    void deleteUpload(String key);

    /** Writes a public, immutable derivative. */
    void putPublic(String key, byte[] bytes, String contentType);

    void deletePublic(String key);
}
