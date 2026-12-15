package com.nivas.notification.provider;

/** A delivery that will fail however often it is retried. */
public class PermanentDeliveryException extends RuntimeException {

    public PermanentDeliveryException(String message) {
        super(message);
    }
}
