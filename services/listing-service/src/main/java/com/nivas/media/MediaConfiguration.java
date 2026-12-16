package com.nivas.media;

import java.net.URI;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * Storage clients, only when uploads are on: a stack without storage starts
 * without them and the API answers 503 {@code uploads_disabled}.
 */
@Configuration
@EnableConfigurationProperties(MediaProperties.class)
public class MediaConfiguration {

    /** Readiness detail {@code media: enabled|disabled} (§A5.0); never a host, bucket or key. */
    @Bean
    org.springframework.boot.health.contributor.HealthIndicator mediaHealthIndicator(MediaProperties properties) {
        return () -> org.springframework.boot.health.contributor.Health.up()
                .withDetail("media", properties.uploadsEnabled() ? "enabled" : "disabled").build();
    }

    @Bean
    @ConditionalOnProperty(name = "nivas.media.uploads-enabled", havingValue = "true")
    MediaStorage mediaStorage(MediaProperties properties) {
        MediaProperties.S3 settings = properties.s3();
        AwsCredentialsProvider credentials = settings.hasStaticCredentials()
                ? StaticCredentialsProvider.create(AwsBasicCredentials.create(settings.accessKey(),
                        settings.secretKey()))
                : DefaultCredentialsProvider.builder().build();
        S3Configuration s3Configuration = S3Configuration.builder()
                .pathStyleAccessEnabled(settings.pathStyle())
                // Plain request bodies: some S3-compatible stores do not take aws-chunked uploads.
                .chunkedEncodingEnabled(false)
                .build();
        Region region = Region.of(settings.region());

        var client = S3Client.builder()
                .region(region)
                .credentialsProvider(credentials)
                .serviceConfiguration(s3Configuration)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                // Checksums only where S3 requires them, for the same reason.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        if (!settings.endpoint().isBlank()) {
            client.endpointOverride(URI.create(settings.endpoint()));
        }

        String presignEndpoint = settings.presignEndpoint().isBlank() ? settings.endpoint()
                : settings.presignEndpoint();
        var presigner = S3Presigner.builder()
                .region(region)
                .credentialsProvider(credentials)
                .serviceConfiguration(s3Configuration);
        if (!presignEndpoint.isBlank()) {
            presigner.endpointOverride(URI.create(presignEndpoint));
        }
        return new S3MediaStorage(client.build(), presigner.build(), properties.bucketUploads(),
                properties.bucketPublic());
    }
}
