package com.nivas.home;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import com.nivas.common.SignedTokens;
import com.nivas.home.dto.HomeDtos.HomePage;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The validators of a home page (W3-QA1-BE2-3, §3.0.1): a strong ETag and a
 * Last-Modified, so a browser or CDN can revalidate and get a 304.
 *
 * <p>A home page is the same for everyone except for one thing: each promoted
 * card's {@code impressionToken} is signed when the page is built, so two
 * builds of the same page differ in their bytes. To keep the ETag strong, this
 * instance keeps the page it last served for each city and serves that same
 * object again while the content is unchanged, so the bytes repeat. The ETag
 * is a hash of the content without the tokens plus the token period, so every
 * instance gives the same content the same ETag.
 *
 * <p>The token period ({@link #TOKEN_PERIOD}) bounds how long a revalidated
 * copy keeps its tokens: the ETag changes when the period does, so a cached
 * token is never older than the period plus the cache lifetime, well inside
 * the token's own 24 hours ({@link SignedTokens#PROMO_WEB_TTL}).
 */
@Component
public class HomeRepresentations {

    /** How long one set of impression tokens is served again. */
    static final Duration TOKEN_PERIOD = Duration.ofHours(6);

    /** The per-response field left out of the content hash. */
    private static final String TOKEN_FIELD = "impressionToken";

    /** One served home page and its validators. */
    public record Served(HomePage page, String etag, Instant lastModified) {
    }

    private final ObjectMapper json;
    private final Clock clock;
    /** Keyed by canonical city slug, "" for the all-India page; only checked cities, so it stays small. */
    private final Map<String, Served> lastServed = new ConcurrentHashMap<>();

    public HomeRepresentations(ObjectMapper json, Clock clock) {
        if (TOKEN_PERIOD.compareTo(SignedTokens.PROMO_WEB_TTL.dividedBy(2)) > 0) {
            throw new IllegalStateException("home token period must stay well inside the promo token lifetime");
        }
        this.json = json;
        this.clock = clock;
    }

    /**
     * The page to send for a freshly built one: the one served before when the
     * content and token period are unchanged, otherwise the fresh page.
     */
    public Served serve(HomePage fresh) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        String etag = etag(fresh, now.toEpochMilli() / TOKEN_PERIOD.toMillis());
        if (fresh.unchecked()) {
            // The city was taken on trust; do not remember arbitrary path values.
            return new Served(fresh, etag, now);
        }
        String key = fresh.city() == null ? "" : fresh.city().slug();
        return lastServed.compute(key,
                (k, prior) -> prior != null && prior.etag().equals(etag) ? prior : new Served(fresh, etag, now));
    }

    private String etag(HomePage page, long period) {
        JsonNode tree = json.valueToTree(page);
        withoutTokens(tree);
        byte[] content = json.writeValueAsBytes(tree);
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(content);
            sha.update(("|" + period).getBytes(StandardCharsets.US_ASCII));
            byte[] digest = Arrays.copyOf(sha.digest(), 18);
            return "\"home-" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always present", e);
        }
    }

    private static void withoutTokens(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove(TOKEN_FIELD);
        }
        for (JsonNode child : node) {
            withoutTokens(child);
        }
    }
}
