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

    /** otp-service's purposes; part of its keys, so a code for one never verifies another. */
    static final String PURPOSE_LOGIN = "LOGIN";
    static final String PURPOSE_VERIFY_PHONE = "VERIFY_PHONE";

    private final ServiceClients clients;

    public OtpClient(ServiceClients clients) {
        this.clients = clients;
    }

    public Sent send(String phone) {
        return send(phone, PURPOSE_LOGIN);
    }

    /**
     * Asks otp-service to text a code. It answers only once the SMS provider has
     * taken the message (BE3-07), so any failure here means no code was sent,
     * and the caller is told {@code sms_unavailable} rather than "code sent".
     */
    public Sent send(String phone, String purpose) {
        return send(phone, purpose, null);
    }

    /**
     * {@code channel} SMS (default, also when null) or WHATSAPP (BE3-20). While
     * WhatsApp is off otp-service answers 400 channel_unavailable, passed on as
     * {@link AuthErrors.ChannelUnavailable} so the web can offer SMS.
     */
    public Sent send(String phone, String purpose, String channel) {
        String wire = channel == null || channel.isBlank() ? "SMS" : channel.strip().toUpperCase(java.util.Locale.ROOT);
        try {
            JsonNode body = clients.call("otp", () -> clients.forService("otp").post()
                    .uri("/internal/otp/send")
                    .body(Map.of("purpose", purpose, "address", phone, "channel", wire))
                    .retrieve()
                    .body(JsonNode.class));
            return new Sent(body.path("resendAfterSeconds").asLong(30), body.path("expiresInSeconds").asLong(600));
        } catch (HttpClientErrorException.TooManyRequests ex) {
            long retryAfter = parseRetryAfter(ex);
            throw new RateLimitExceededException(
                    "Too many codes requested for this number. Try again in %d seconds.".formatted(retryAfter),
                    java.time.Duration.ofSeconds(retryAfter));
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode().isSameCodeAs(HttpStatusCode.valueOf(400))
                    && ex.getResponseBodyAsString().contains("\"channel_unavailable\"")) {
                throw new AuthErrors.ChannelUnavailable();
            }
            throw ex;
        } catch (RuntimeException ex) {
            // otp-service's own 503 sms_unavailable, its timeout, or it being
            // down: in every case nothing was sent.
            throw new AuthErrors.SmsUnavailable();
        }
    }

    public boolean verify(String phone, String code) {
        return verify(phone, code, PURPOSE_LOGIN);
    }

    public boolean verify(String phone, String code, String purpose) {
        try {
            JsonNode body = clients.call("otp", () -> clients.forService("otp").post()
                    .uri("/internal/otp/verify")
                    .body(Map.of("purpose", purpose, "address", phone, "code", code))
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
