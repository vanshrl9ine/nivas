package com.nivas.otp;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;

import com.nivas.client.ServiceClients;

/**
 * otp-service's view of {@code POST /internal/notifications/otp} (backlog
 * §3.17.1): hands over a code and waits until notification-service says it has
 * gone out. The read timeout is otp-service's 6 s client timeout.
 *
 * <p>Never retried here (notification-service already retries the provider
 * once) and never logged with the code.
 */
@Component
public class NotificationClient {

    /** The code did not go out. */
    public static final class Refused extends RuntimeException {

        private final boolean destinationLimited;
        private final boolean channelUnavailable;
        private final Duration retryAfter;

        Refused(boolean destinationLimited, Duration retryAfter, String message) {
            this(destinationLimited, false, retryAfter, message);
        }

        private Refused(boolean destinationLimited, boolean channelUnavailable, Duration retryAfter, String message) {
            super(message);
            this.destinationLimited = destinationLimited;
            this.channelUnavailable = channelUnavailable;
            this.retryAfter = retryAfter;
        }

        /** 400 channel_unavailable: codes cannot go on this channel here (WhatsApp while it is off, BE3-20). */
        static Refused onUnavailableChannel() {
            return new Refused(false, true, null, "channel_unavailable");
        }

        public boolean channelUnavailable() {
            return channelUnavailable;
        }

        /** 429 destination_limited: too many messages to this number; anything else is "unavailable". */
        public boolean destinationLimited() {
            return destinationLimited;
        }

        public Duration retryAfter() {
            return retryAfter;
        }
    }

    private final ServiceClients clients;

    public NotificationClient(ServiceClients clients) {
        this.clients = clients;
    }

    /** Returns only once the code was sent; otherwise throws {@link Refused}. */
    public void sendOtp(OtpPurpose purpose, String channel, String address, String code, String dedupeKey,
            long expiresInMinutes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("purpose", wireName(purpose));
        body.put("channel", channel);
        body.put("address", address);
        body.put("code", code);
        body.put("dedupeKey", dedupeKey);
        body.put("expiresInMinutes", expiresInMinutes);
        try {
            clients.call("notification", () -> clients.forService("notification").post()
                    .uri("/internal/notifications/otp")
                    .body(body)
                    .retrieve()
                    .toBodilessEntity());
        } catch (HttpStatusCodeException ex) {
            if (ex.getStatusCode().isSameCodeAs(HttpStatus.TOO_MANY_REQUESTS)) {
                throw new Refused(true, retryAfter(ex), "destination_limited");
            }
            if (ex.getStatusCode().isSameCodeAs(HttpStatus.BAD_REQUEST)
                    && ex.getResponseBodyAsString().contains("\"channel_unavailable\"")) {
                throw Refused.onUnavailableChannel();
            }
            throw new Refused(false, null, "notification-service answered " + ex.getStatusCode().value());
        } catch (RuntimeException ex) {
            // Timeout, connection refused, open breaker.
            throw new Refused(false, null, "notification-service unreachable: " + ex.getClass().getSimpleName());
        }
    }

    /** The contract's name for each purpose: otp-service's LOGIN is SIGN_IN on the wire. */
    static String wireName(OtpPurpose purpose) {
        return purpose == OtpPurpose.LOGIN ? "SIGN_IN" : purpose.name();
    }

    private static Duration retryAfter(HttpStatusCodeException ex) {
        String header = ex.getResponseHeaders() == null ? null : ex.getResponseHeaders().getFirst("Retry-After");
        try {
            return Duration.ofSeconds(header == null ? 3600 : Long.parseLong(header.trim()));
        } catch (NumberFormatException nfe) {
            return Duration.ofHours(1);
        }
    }
}
