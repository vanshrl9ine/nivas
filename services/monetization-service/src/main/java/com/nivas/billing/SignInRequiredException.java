package com.nivas.billing;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * 401 {@code unauthenticated}, the shared handler's code, for a public endpoint
 * asked something only a signed-in caller may ask ({@code /packages?listingId=}).
 */
public class SignInRequiredException extends ApiException {

    public SignInRequiredException(String message) {
        super(HttpStatus.UNAUTHORIZED, "unauthenticated", message);
    }
}
