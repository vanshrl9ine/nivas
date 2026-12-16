package com.nivas.media;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code nivas.media.*}: photo upload settings (§A5.4, §3.18). Uploads are off
 * by default; the listing form then shows link inputs instead.
 *
 * @param imageUrlHosts hosts a pasted https image link may come from
 */
@ConfigurationProperties("nivas.media")
public record MediaProperties(
        @DefaultValue("false") boolean uploadsEnabled,
        @DefaultValue S3 s3,
        @DefaultValue("nivas-uploads") String bucketUploads,
        @DefaultValue("nivas-media") String bucketPublic,
        @DefaultValue("http://localhost:9000/nivas-media") String baseUrl,
        @DefaultValue("PT24H") Duration orphanTtl,
        @DefaultValue("images.unsplash.com") List<String> imageUrlHosts,
        @DefaultValue Worker worker) {

    /** Accepted upload types; anything else (HEIC, GIF, SVG) is refused. */
    public static final List<String> TYPES = List.of("image/jpeg", "image/png", "image/webp");
    public static final long MAX_BYTES = 10L * 1024 * 1024;
    public static final int MIN_WIDTH = 800;
    public static final int MIN_HEIGHT = 600;
    public static final int MAX_PER_LISTING = 20;

    /**
     * @param endpoint        empty for AWS itself
     * @param presignEndpoint the address browsers reach storage at, when it is
     *                        not {@code endpoint} (a compose network name, say)
     */
    public record S3(@DefaultValue("") String endpoint, @DefaultValue("") String presignEndpoint,
            @DefaultValue("ap-south-1") String region, @DefaultValue("false") boolean pathStyle,
            @DefaultValue("") String accessKey, @DefaultValue("") String secretKey) {

        public boolean hasStaticCredentials() {
            return !accessKey.isBlank() && !secretKey.isBlank();
        }
    }

    /**
     * @param pollInterval how often the worker looks for queued uploads
     * @param threads      uploads processed at once per instance
     */
    public record Worker(@DefaultValue("PT2S") Duration pollInterval, @DefaultValue("2") int threads,
            @DefaultValue("PT1H") Duration cleanupInterval) {
    }

    /** The public URL of a derivative, e.g. {@code m/{id}/1600.jpg}. */
    public String publicUrl(String key) {
        return baseUrl.endsWith("/") ? baseUrl + key : baseUrl + "/" + key;
    }

    /** Whether a pasted image link may be stored: https, from an allowed host or our own media host. */
    public boolean isAllowedImageUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (url.trim().regionMatches(true, 0, baseUrl, 0, baseUrl.length()) && !host.isEmpty()) {
            return true;
        }
        return "https".equalsIgnoreCase(uri.getScheme()) && imageUrlHosts.stream()
                .map(allowed -> allowed.trim().toLowerCase(Locale.ROOT))
                .anyMatch(allowed -> !allowed.isEmpty() && host.equals(allowed));
    }
}
