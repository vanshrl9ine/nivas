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

    /**
     * Whether a pasted image link from another site may be stored (review
     * B1-W2-4): parsed, not prefix-matched. https, no user info, no query or
     * fragment, the default port, and a host equal (ignoring case) to one of
     * {@code imageUrlHosts}. Links on our own media host are not "pasted": see
     * {@link #mediaIdOf}.
     */
    public boolean isAllowedImageUrl(String url) {
        URI uri = parse(url);
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getHost() == null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return imageUrlHosts.stream()
                .map(allowed -> allowed.trim().toLowerCase(Locale.ROOT))
                .anyMatch(allowed -> !allowed.isEmpty() && host.equals(allowed));
    }

    /** Whether the link points at our own media host (scheme, host and port of {@code baseUrl}). */
    public boolean isOnMediaHost(String url) {
        URI uri = parse(url);
        URI base = parse(baseUrl);
        return uri != null && base != null && uri.getHost() != null && base.getHost() != null
                && base.getScheme().equalsIgnoreCase(uri.getScheme())
                && base.getHost().equalsIgnoreCase(uri.getHost())
                && effectivePort(base) == effectivePort(uri);
    }

    /**
     * The upload behind a link on our media host, or null: the link must be
     * exactly a derivative path {@code {basePath}/m/{uuid}/{file}} with no user
     * info, query or fragment, so the ownership check always applies to it.
     */
    public java.util.UUID mediaIdOf(String url) {
        if (!isOnMediaHost(url)) {
            return null;
        }
        URI uri = parse(url);
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return null;
        }
        String basePath = stripTrailingSlash(parse(baseUrl).normalize().getRawPath());
        String path = uri.normalize().getRawPath();
        if (path == null || !path.startsWith(basePath + "/m/")) {
            return null;
        }
        String[] rest = path.substring(basePath.length() + 3).split("/", -1);
        if (rest.length != 2 || !rest[1].matches("[0-9a-z]+\\.jpg")) {
            return null;
        }
        try {
            java.util.UUID id = java.util.UUID.fromString(rest[0]);
            return id.toString().equals(rest[0].toLowerCase(Locale.ROOT)) ? id : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static URI parse(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            return uri.isAbsolute() && !uri.isOpaque() ? uri : null;
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
    }

    private static String stripTrailingSlash(String path) {
        if (path == null) {
            return "";
        }
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }
}
