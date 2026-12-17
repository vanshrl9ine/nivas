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

    /** The breaker for SMS codes and checks, and the one for WhatsApp codes. */
    static final String BREAKER = "otp";
    static final String BREAKER_WHATSAPP = "otp-whatsapp";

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
        // Review B3-W3-2: WhatsApp codes have their own breaker, so a WhatsApp outage cannot stop SMS sign-in.
        String breaker = "WHATSAPP".equals(wire) ? BREAKER_WHATSAPP : BREAKER;
        Answer answer;
        try {
            answer = clients.call(breaker, () -> clients.forService("otp").post()
                    .uri("/internal/otp/send")
                    .body(Map.of("purpose", purpose, "address", phone, "channel", wire))
                    .exchange(OtpClient::answer));
        } catch (RuntimeException ex) {
            // otp-service's own 503 sms_unavailable, its timeout, or it being
            // down: in every case nothing was sent.
            throw new AuthErrors.SmsUnavailable();
        }
        if (answer.status() == 429) {
            long retryAfter = parseRetryAfter(answer.retryAfter());
            throw new RateLimitExceededException(
                    "Too many codes requested for this number. Try again in %d seconds.".formatted(retryAfter),
                    java.time.Duration.ofSeconds(retryAfter));
        }
        if (answer.status() == 400 && answer.text().contains("\"channel_unavailable\"")) {
            throw new AuthErrors.ChannelUnavailable();
        }
        if (answer.status() >= 400) {
            throw answer.asException();
        }
        JsonNode body = answer.json();
        return new Sent(body.path("resendAfterSeconds").asLong(30), body.path("expiresInSeconds").asLong(600));
    }

    public boolean verify(String phone, String code) {
        return verify(phone, code, PURPOSE_LOGIN);
    }

    public boolean verify(String phone, String code, String purpose) {
        Answer answer;
        try {
            answer = clients.call(BREAKER, () -> clients.forService("otp").post()
                    .uri("/internal/otp/verify")
                    .body(Map.of("purpose", purpose, "address", phone, "code", code))
                    .exchange(OtpClient::answer));
        } catch (RuntimeException ex) {
            throw new ServiceUnavailableException("Codes cannot be checked right now. Try again shortly.");
        }
        if (answer.status() == 429) {
            return false;
        }
        if (answer.status() >= 400) {
            throw answer.asException();
        }
        return answer.json() != null && answer.json().path("verified").asBoolean(false);
    }

    /**
     * Review B3-W3-2: a 4xx from otp-service is an answer (a limit, a channel that is
     * off, a bad request), read here inside exchange() so it never counts towards
     * opening the breaker; a 5xx is thrown and counts.
     */
    private static Answer answer(org.springframework.http.HttpRequest request,
            org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response)
            throws java.io.IOException {
        HttpStatusCode status = response.getStatusCode();
        if (status.is2xxSuccessful()) {
            return new Answer(status.value(), null, response.bodyTo(JsonNode.class), "");
        }
        if (status.is4xxClientError()) {
            return new Answer(status.value(), response.getHeaders().getFirst("Retry-After"), null,
                    new String(response.getBody().readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8));
        }
        throw new IllegalStateException("otp-service answered " + status.value());
    }

    /** What otp-service answered, when it is an answer rather than a failure. */
    private record Answer(int status, String retryAfter, JsonNode json, String text) {

        HttpClientErrorException asException() {
            return HttpClientErrorException.create(HttpStatusCode.valueOf(status), "otp-service answered " + status,
                    new org.springframework.http.HttpHeaders(), text.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static long parseRetryAfter(String header) {
        try {
            return header == null ? 30 : Long.parseLong(header.trim());
        } catch (NumberFormatException nfe) {
            return 30;
        }
    }

    public record Sent(long resendAfterSeconds, long expiresInSeconds) {
    }
}
