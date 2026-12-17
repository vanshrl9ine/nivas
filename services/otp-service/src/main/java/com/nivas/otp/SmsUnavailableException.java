package com.nivas.otp;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** No code went out: SMS is disabled here, the provider failed, or notification-service did not answer. */
public class SmsUnavailableException extends ApiException {

    public SmsUnavailableException() {
        super(HttpStatus.SERVICE_UNAVAILABLE, "sms_unavailable", "The code could not be sent. Try again shortly.");
    }
}
