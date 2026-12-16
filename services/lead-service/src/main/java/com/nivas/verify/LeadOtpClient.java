package com.nivas.verify;

import java.time.Duration;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import com.nivas.client.ServiceClients;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.common.exception.ServiceUnavailableException;

import tools.jackson.databind.JsonNode;

/** lead-service's view of otp-service, for {@code LEAD_CONTACT} codes only (F-28). Fails closed. */
@Component
public class LeadOtpClient {

    static final String PURPOSE = "LEAD_CONTACT";
    private static final String OTP = "otp";

    /** 503 {@code sms_unavailable}: no code went out. */
    public static class SmsUnavailable extends ApiException {
        public SmsUnavailable() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "sms_unavailable",
                    "We cannot send a code right now. Try again shortly, or sign in to enquire.");
        }
    }

    private final ServiceClients clients;

    public LeadOtpClient(ServiceClients clients) {
        this.clients = clients;
    }

    /** @return seconds until another code may be asked for */
    public long send(String phone) {
        try {
            JsonNode body = clients.call(OTP, () -> clients.forService(OTP).post()
                    .uri("/internal/otp/send")
                    .body(Map.of("purpose", PURPOSE, "address", phone, "channel", "SMS"))
                    .retrieve()
                    .body(JsonNode.class));
            return body == null ? 30 : body.path("resendAfterSeconds").asLong(30);
        } catch (HttpClientErrorException.TooManyRequests ex) {
            long retryAfter = retryAfter(ex);
            throw new RateLimitExceededException(
                    "Too many codes requested for this number. Try again in %d seconds.".formatted(retryAfter),
                    Duration.ofSeconds(retryAfter));
        } catch (RuntimeException ex) {
            throw new SmsUnavailable();
        }
    }

    /** False for a wrong, expired or used code, or when otp-service refuses more guesses. */
    public boolean verify(String phone, String code) {
        try {
            JsonNode body = clients.call(OTP, () -> clients.forService(OTP).post()
                    .uri("/internal/otp/verify")
                    .body(Map.of("purpose", PURPOSE, "address", phone, "code", code))
                    .retrieve()
                    .body(JsonNode.class));
            return body != null && body.path("verified").asBoolean(false);
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode().value() == 429 || ex.getStatusCode().value() == 400) {
                return false;
            }
            throw new ServiceUnavailableException("Codes cannot be checked right now. Try again shortly.");
        } catch (RuntimeException ex) {
            throw new ServiceUnavailableException("Codes cannot be checked right now. Try again shortly.");
        }
    }

    private static long retryAfter(HttpClientErrorException ex) {
        String header = ex.getResponseHeaders() == null ? null : ex.getResponseHeaders().getFirst("Retry-After");
        try {
            return header == null ? 60 : Long.parseLong(header.trim());
        } catch (NumberFormatException nfe) {
            return 60;
        }
    }
}
