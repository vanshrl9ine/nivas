package com.nivas.common.exception;

import org.springframework.http.HttpStatus;

/**
 * A service this one depends on did not answer, and there is no sensible
 * fallback. A 503 tells the client to retry; a 500 would say we are broken.
 */
public class ServiceUnavailableException extends ApiException {

    public ServiceUnavailableException(String message) {
        super(HttpStatus.SERVICE_UNAVAILABLE, "dependency_unavailable", message);
    }
}
