package com.nivas.common.exception;

import java.util.List;

import org.springframework.http.HttpStatus;

/**
 * A request that is well-formed but not acceptable yet, with every reason at
 * once: a 400 with code {@code validation_failed} and an {@code errors} array
 * of {@code {field, message}}, the same shape as a request-body validation
 * failure, so a client renders both the same way.
 */
public class ValidationException extends ApiException {

    public ValidationException(String message, List<FieldError> errors) {
        super(HttpStatus.BAD_REQUEST, "validation_failed", message, errors);
    }
}
