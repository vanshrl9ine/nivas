package com.nivas.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.utility.DockerImageName;

import com.nivas.testsupport.RequiresDocker;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * {@link S3MediaStorage} against a real MinIO (BE1-14, DEC-40): the presigned
 * PUT is bound to its key, type and length by real storage, and the original
 * and derivative calls work as against S3.
 *
 * <p>Where the MinIO image cannot be pulled (this team's sandbox), the class is
 * skipped with that reason. In GitHub Actions, or with
 * {@code NIVAS_REQUIRE_MINIO=true}, an unavailable image is a failure instead,
 * so CI always runs it.
 */
@RequiresDocker
class MinioStorageIT {

    // MinIO no longer publishes minio/minio to anonymous pulls (Docker Hub or quay.io), so
    // the default is the same upstream release as republished by Coolify; it has the
    // upstream entrypoint, so MinIOContainer runs it as is. NIVAS_MINIO_IMAGE overrides it.
    static final String IMAGE = System.getenv().getOrDefault("NIVAS_MINIO_IMAGE",
            "coollabsio/minio:RELEASE.2025-04-22T22-12-26Z");
    static final String UPLOADS = "nivas-uploads";
    static final String MEDIA = "nivas-media";

    static MinIOContainer minio;
    static S3MediaStorage storage;
    static S3Client admin;

    @BeforeAll
    static void start() {
        minio = new MinIOContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("minio/minio"));
        try {
            minio.start();
        } catch (RuntimeException e) {
            boolean required = "true".equalsIgnoreCase(System.getenv("GITHUB_ACTIONS"))
                    || "true".equalsIgnoreCase(System.getenv("NIVAS_REQUIRE_MINIO"));
            if (required) {
                throw e;
            }
            Assumptions.abort("MinIO image " + IMAGE + " is not available here (" + rootCause(e)
                    + "); MediaFlowIT covers the flow with the in-process S3 stand-in, and CI runs this class "
                    + "(DEC-40)");
        }
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(minio.getUserName(), minio.getPassword()));
        S3Configuration config = S3Configuration.builder().pathStyleAccessEnabled(true)
                .chunkedEncodingEnabled(false).build();
        admin = S3Client.builder().region(Region.AP_SOUTH_1).credentialsProvider(credentials)
                .endpointOverride(URI.create(minio.getS3URL())).serviceConfiguration(config)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED).build();
        awaitCredentials();
        admin.createBucket(b -> b.bucket(UPLOADS));
        admin.createBucket(b -> b.bucket(MEDIA));
        S3Presigner presigner = S3Presigner.builder().region(Region.AP_SOUTH_1).credentialsProvider(credentials)
                .endpointOverride(URI.create(minio.getS3URL())).serviceConfiguration(config).build();
        storage = new S3MediaStorage(admin, presigner, UPLOADS, MEDIA);
    }

    /**
     * MinIO can answer its health check a moment before it accepts the root credentials, so
     * the first call is retried for up to 60 s before the buckets are created.
     */
    static void awaitCredentials() {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (true) {
            try {
                admin.listBuckets();
                return;
            } catch (software.amazon.awssdk.core.exception.SdkException e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    @AfterAll
    static void stop() {
        if (minio != null) {
            minio.stop();
        }
    }

    @Test
    void presignedPutIsBoundToKeyTypeAndLength() throws Exception {
        byte[] photo = ImageProcessorTestImages.jpeg(1200, 900);
        String key = "incoming/" + UUID.randomUUID() + "/" + UUID.randomUUID();
        String url = storage.presignUpload(key, "image/jpeg", photo.length, Duration.ofMinutes(5)).url().toString();

        assertThat(put(url.replace(key, "incoming/elsewhere/" + UUID.randomUUID()), "image/jpeg", photo))
                .isEqualTo(403);
        assertThat(put(url, "image/png", photo)).isEqualTo(403);
        int bigger = put(url, "image/jpeg", Arrays.copyOf(photo, photo.length + 1000));
        assertThat(bigger).isGreaterThanOrEqualTo(400);
        assertThat(storage.uploadedSize(key)).isEmpty();

        assertThat(put(url, "image/jpeg", photo)).isEqualTo(200);
        assertThat(storage.uploadedSize(key)).contains((long) photo.length);
    }

    @Test
    void originalsInDerivativesOutAndDeletes() throws Exception {
        byte[] photo = ImageProcessorTestImages.jpeg(1700, 1200);
        String key = "incoming/" + UUID.randomUUID() + "/" + UUID.randomUUID();
        assertThat(put(storage.presignUpload(key, "image/jpeg", photo.length, Duration.ofMinutes(5)).url()
                .toString(), "image/jpeg", photo)).isEqualTo(200);

        assertThat(storage.readUpload(key, photo.length - 1)).isEmpty();
        byte[] read = storage.readUpload(key, MediaProperties.MAX_BYTES).orElseThrow();
        ImageProcessor.Ready ready = (ImageProcessor.Ready) ImageProcessor.process(read);
        String derivative = "m/" + UUID.randomUUID() + "/1600.jpg";
        storage.putPublic(derivative, ready.files().get("1600.jpg"), "image/jpeg");
        var head = admin.headObject(h -> h.bucket(MEDIA).key(derivative));
        assertThat(head.cacheControl()).isEqualTo("public, max-age=31536000, immutable");
        assertThat(head.contentType()).isEqualTo("image/jpeg");

        storage.deleteUpload(key);
        storage.deletePublic(derivative);
        assertThat(storage.uploadedSize(key)).isEmpty();
        assertThat(storage.readUpload(key, MediaProperties.MAX_BYTES)).isEmpty();
    }

    static int put(String url, String type, byte[] bytes) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", type)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    static String rootCause(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }
}
