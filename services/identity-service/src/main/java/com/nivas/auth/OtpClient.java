package com.nivas.auth;

import java.util.Map;

import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.common.exception.ServiceUnavailableException;

import tools.jackson.databind.JsonNode;

/**
 * identity-service's view of otp-service.
 *
 * <p>No fallback on purpose: if codes cannot be checked, phone sign-in must fail
 * closed. The breaker only makes it fail fast.
 */
@Component
public class OtpClient {

    static final String PURPOSE_LOGIN = "LOGIN";

    private final ServiceClients clients;

    public OtpClient(ServiceClients clients) {
        this.clients = clients;
    }

    public Sent send(String phone) {
        try {
            JsonNode body = clients.call("otp", () -> clients.forService("otp").post()
                    .uri("/internal/otp/send")
                    .body(Map.of("purpose", PURPOSE_LOGIN, "address", phone, "channel", "SMS"))
                    .retrieve()
                    .body(JsonNode.class));
            return new Sent(body.path("resendAfterSeconds").asLong(30), body.path("expiresInSeconds").asLong(600));
        } catch (HttpClientErrorException.TooManyRequests ex) {
            long retryAfter = parseRetryAfter(ex);
            throw new RateLimitExceededException(
                    "Too many codes requested for this number. Try again in %d seconds.".formatted(retryAfter),
                    java.time.Duration.ofSeconds(retryAfter));
        } catch (HttpClientErrorException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ServiceUnavailableException("Codes cannot be sent right now. Try again shortly.");
        }
    }

    public boolean verify(String phone, String code) {
        try {
            JsonNode body = clients.call("otp", () -> clients.forService("otp").post()
                    .uri("/internal/otp/verify")
                    .body(Map.of("purpose", PURPOSE_LOGIN, "address", phone, "code", code))
                    .retrieve()
                    .body(JsonNode.class));
            return body != null && body.path("verified").asBoolean(false);
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode().isSameCodeAs(HttpStatusCode.valueOf(429))) {
                return false;
            }
            throw ex;
        } catch (RuntimeException ex) {
            throw new ServiceUnavailableException("Codes cannot be checked right now. Try again shortly.");
        }
    }

    private static long parseRetryAfter(HttpClientErrorException ex) {
        String header = ex.getResponseHeaders() == null ? null : ex.getResponseHeaders().getFirst("Retry-After");
        try {
            return header == null ? 30 : Long.parseLong(header);
        } catch (NumberFormatException nfe) {
            return 30;
        }
    }

    public record Sent(long resendAfterSeconds, long expiresInSeconds) {
    }
}
