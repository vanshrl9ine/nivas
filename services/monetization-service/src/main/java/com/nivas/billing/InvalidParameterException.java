package com.nivas.billing;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** 400 {@code invalid_parameter}, the code the shared handler uses for an unusable request value. */
public class InvalidParameterException extends ApiException {

    public InvalidParameterException(String message) {
        super(HttpStatus.BAD_REQUEST, "invalid_parameter", message);
    }
}
