package com.nivas.place;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** The places API's errors, with the codes §3.1 names. */
public final class PlaceProblems {

    private PlaceProblems() {
    }

    /** 404 {@code place_not_found}: no such city, or no such locality in it. */
    public static final class PlaceNotFound extends ApiException {
        public PlaceNotFound(String message) {
            super(HttpStatus.NOT_FOUND, "place_not_found", message);
        }
    }

    /** 400 {@code invalid_parameter}: a required parameter is missing or unusable. */
    public static final class InvalidParameter extends ApiException {
        public InvalidParameter(String message) {
            super(HttpStatus.BAD_REQUEST, "invalid_parameter", message);
        }
    }
}
