package com.nivas.common.exception;

import org.springframework.http.HttpStatus;

/** A query or path parameter outside what the endpoint accepts: 400 {@code invalid_parameter}. */
public class InvalidParameterException extends ApiException {

    public InvalidParameterException(String message) {
        super(HttpStatus.BAD_REQUEST, "invalid_parameter", message);
    }
}
