package com.nivas.client;

import java.util.Optional;

/** Supplies the bearer token this service presents when calling another. */
public interface ServiceTokenProvider {

    String token();

    /**
     * A token only if one is at hand now, never waiting on the token endpoint or
     * on another caller's refresh. For best-effort calls with a tight time budget,
     * which skip their work when this is empty.
     */
    default Optional<String> tokenIfReady() {
        return Optional.of(token());
    }

    /** Forget the cached token, e.g. after a 401 that suggests a key rotation. */
    default void invalidate() {
    }
}
