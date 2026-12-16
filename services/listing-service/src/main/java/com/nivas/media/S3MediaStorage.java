package com.nivas.media;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * {@link MediaStorage} on any S3-compatible store. Only object keys are ever
 * logged: never a presigned URL (it is a bearer credential) or a key pair.
 */
public class S3MediaStorage implements MediaStorage, AutoCloseable {

    static final String IMMUTABLE = "public, max-age=31536000, immutable";

    private static final Logger log = LoggerFactory.getLogger(S3MediaStorage.class);

    private final S3Client s3;
    private final S3Presigner presigner;
    private final String uploads;
    private final String media;

    public S3MediaStorage(S3Client s3, S3Presigner presigner, String uploadsBucket, String publicBucket) {
        this.s3 = s3;
        this.presigner = presigner;
        this.uploads = uploadsBucket;
        this.media = publicBucket;
    }

    @Override
    public PresignedPut presignUpload(String key, String contentType, long contentLength, Duration expiry) {
        var presigned = presigner.presignPutObject(request -> request
                .signatureDuration(expiry)
                .putObjectRequest(put -> put.bucket(uploads).key(key).contentType(contentType)
                        .contentLength(contentLength)));
        return new PresignedPut(URI.create(presigned.url().toString()), contentType);
    }

    @Override
    public Optional<Long> uploadedSize(String key) {
        try {
            return Optional.of(s3.headObject(head -> head.bucket(uploads).key(key)).contentLength());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public Optional<byte[]> readUpload(String key, long maxBytes) {
        try (ResponseInputStream<GetObjectResponse> in = s3.getObject(get -> get.bucket(uploads).key(key))) {
            Long length = in.response().contentLength();
            if (length != null && length > maxBytes) {
                return Optional.empty();
            }
            byte[] bytes = readAtMost(in, maxBytes);
            return bytes == null ? Optional.empty() : Optional.of(bytes);
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new IllegalStateException("Could not read upload " + key, e);
        }
    }

    @Override
    public void deleteUpload(String key) {
        s3.deleteObject(delete -> delete.bucket(uploads).key(key));
        log.debug("Deleted upload {}", key);
    }

    @Override
    public void putPublic(String key, byte[] bytes, String contentType) {
        s3.putObject(put -> put.bucket(media).key(key).contentType(contentType).cacheControl(IMMUTABLE)
                .contentLength((long) bytes.length), RequestBody.fromBytes(bytes));
    }

    @Override
    public void deletePublic(String key) {
        s3.deleteObject(delete -> delete.bucket(media).key(key));
    }

    @Override
    public void close() {
        presigner.close();
        s3.close();
    }

    /** Null when the stream holds more than {@code maxBytes}. */
    private static byte[] readAtMost(InputStream in, long maxBytes) throws IOException {
        byte[] bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBytes + 1));
        return bytes.length > maxBytes ? null : bytes;
    }
}
