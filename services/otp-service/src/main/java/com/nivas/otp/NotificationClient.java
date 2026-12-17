package com.nivas.otp;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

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

    /** The breaker for SMS codes, and the one for WhatsApp codes. */
    static final String BREAKER = "notification";
    static final String BREAKER_WHATSAPP = "notification-whatsapp";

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
        // Review B3-W3-2: 400 and 429 are answers, read inside exchange() so they never count
        // towards opening the breaker; only 5xx, other errors and timeouts do. WhatsApp has its
        // own breaker, so a WhatsApp outage cannot stop SMS codes.
        String breaker = "WHATSAPP".equals(channel) ? BREAKER_WHATSAPP : BREAKER;
        Answer answer;
        try {
            answer = clients.call(breaker, () -> clients.forService("notification").post()
                    .uri("/internal/notifications/otp")
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (response.getStatusCode().is2xxSuccessful()) {
                            return new Answer(status, null, "");
                        }
                        if (status == 400 || status == 429) {
                            return new Answer(status, response.getHeaders().getFirst("Retry-After"),
                                    new String(response.getBody().readNBytes(4096), StandardCharsets.UTF_8));
                        }
                        throw new IllegalStateException("notification-service answered " + status);
                    }));
        } catch (RuntimeException ex) {
            // 5xx, timeout, connection refused, open breaker.
            throw new Refused(false, null, "notification-service unavailable: " + ex.getClass().getSimpleName());
        }
        if (answer.status() == 429) {
            throw new Refused(true, retryAfter(answer.retryAfter()), "destination_limited");
        }
        if (answer.status() == 400) {
            if (answer.body().contains("\"channel_unavailable\"")) {
                throw Refused.onUnavailableChannel();
            }
            throw new Refused(false, null, "notification-service answered 400");
        }
    }

    /** What notification-service answered, when it is an answer rather than a failure. */
    private record Answer(int status, String retryAfter, String body) {
    }

    /** The contract's name for each purpose: otp-service's LOGIN is SIGN_IN on the wire. */
    static String wireName(OtpPurpose purpose) {
        return purpose == OtpPurpose.LOGIN ? "SIGN_IN" : purpose.name();
    }

    private static Duration retryAfter(String header) {
        try {
            return Duration.ofSeconds(header == null ? 3600 : Long.parseLong(header.trim()));
        } catch (NumberFormatException nfe) {
            return Duration.ofHours(1);
        }
    }
}
