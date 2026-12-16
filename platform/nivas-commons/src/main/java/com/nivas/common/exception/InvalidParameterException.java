package com.nivas.common.exception;

import java.util.List;

import org.springframework.http.HttpStatus;

/**
 * A parameter outside what the endpoint accepts: 400 {@code invalid_parameter}.
 * With field errors when it names a body field, so a form can show it there.
 */
public class InvalidParameterException extends ApiException {

    public InvalidParameterException(String message) {
        super(HttpStatus.BAD_REQUEST, "invalid_parameter", message);
    }

    public InvalidParameterException(String message, List<FieldError> errors) {
        super(HttpStatus.BAD_REQUEST, "invalid_parameter", message, errors);
    }
}
