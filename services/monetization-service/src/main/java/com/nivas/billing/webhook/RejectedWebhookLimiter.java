package com.nivas.billing.webhook;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import com.nivas.config.PaymentProperties;

/**
 * Counts webhook deliveries with a bad signature per sending address, per
 * minute (BE2-08). Past the allowance, the address's deliveries are refused
 * with 429 before they are read or stored, so a forger cannot fill
 * {@code payment_events}. Held in memory per instance; addresses are kept only
 * as hashes and only for the current minute.
 */
@Component
public class RejectedWebhookLimiter {

    private static final int PRUNE_ABOVE = 10_000;

    private record Window(long minute, int count) {
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final PaymentProperties properties;
    private final Clock clock;

    public RejectedWebhookLimiter(PaymentProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** Whether this address has used up its allowance of rejected deliveries this minute. */
    public boolean blocked(String ip) {
        if (ip == null) {
            return false;
        }
        Window window = windows.get(key(ip));
        return window != null && window.minute() == minute() && window.count() >= properties.rejectedWebhooksPerMinute();
    }

    /** Counts one rejected delivery from this address. */
    public void rejected(String ip) {
        if (ip == null) {
            return;
        }
        long minute = minute();
        if (windows.size() > PRUNE_ABOVE) {
            windows.values().removeIf(w -> w.minute() != minute);
        }
        windows.compute(key(ip), (k, w) -> w == null || w.minute() != minute
                ? new Window(minute, 1) : new Window(minute, w.count() + 1));
    }

    private long minute() {
        return clock.millis() / 60_000;
    }

    private static String key(String ip) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(ip.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
