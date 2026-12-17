package com.nivas.moderation;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.nivas.client.ServiceTokenProvider;
import com.nivas.seller.SellerProfile;
import com.nivas.seller.SellerProfileRepository;

/**
 * Whether a reporter has a verified phone, which decides whether their report
 * counts towards hiding a listing (DEC-15).
 *
 * <p>The answer comes from listing's replica of {@code nivas.user.v1}, which
 * trails identity by up to a second, and the web sends a report straight
 * after the reporter verifies their phone (W3-QA1-BE1-1). So when the replica
 * says unverified, identity is asked directly (DEC-108 b), with a short time
 * budget and only with a service token already at hand. If identity does not
 * answer in time, or at all, the replica's answer stands: the report is still
 * stored, only not counted.
 *
 * <p>Called before the report's transaction, so no row lock or connection is
 * held during the call.
 */
@Component
public class ReporterVerification {

    private static final Logger log = LoggerFactory.getLogger(ReporterVerification.class);

    /** {@code GET /internal/users/{id}/phone-verification} on identity-service. */
    record PhoneVerification(UUID userId, boolean phoneVerified) {
    }

    private final SellerProfileRepository profiles;
    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final RestClient identity;

    public ReporterVerification(SellerProfileRepository profiles, ObjectProvider<ServiceTokenProvider> tokens,
            RestClient.Builder builder,
            @Value("${nivas.services.identity:http://localhost:8081}") String identityUrl,
            @Value("${nivas.listing.identity-check-timeout:PT0.5S}") Duration timeout) {
        this.profiles = profiles;
        this.tokens = tokens;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        this.identity = builder.clone().baseUrl(identityUrl).requestFactory(factory).build();
    }

    /** False for a signed-out reporter. */
    public boolean phoneVerified(UUID userId) {
        if (userId == null) {
            return false;
        }
        if (profiles.findById(userId).map(SellerProfile::isPhoneVerified).orElse(false)) {
            return true;
        }
        return askIdentity(userId);
    }

    private boolean askIdentity(UUID userId) {
        ServiceTokenProvider provider = tokens.getIfAvailable();
        if (provider == null) {
            return false;
        }
        try {
            Optional<String> token = provider.tokenIfReady();
            if (token.isEmpty()) {
                log.info("No service token at hand; the reporter's phone counts as the replica has it");
                return false;
            }
            PhoneVerification answer = identity.get()
                    .uri("/internal/users/{id}/phone-verification", userId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token.get())
                    .retrieve()
                    .body(PhoneVerification.class);
            return answer != null && answer.phoneVerified();
        } catch (RuntimeException e) {
            log.warn("Identity did not confirm the reporter's phone; the replica's answer stands: {}", e.toString());
            return false;
        }
    }
}
