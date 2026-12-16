package com.nivas.client;

/** Supplies the bearer token this service presents when calling another. */
public interface ServiceTokenProvider {

    String token();

    /** Forget the cached token, e.g. after a 401 that suggests a key rotation. */
    default void invalidate() {
    }
}
