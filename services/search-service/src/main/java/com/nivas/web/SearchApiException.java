package com.nivas.web;

import java.util.List;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * An error with one of the stable codes search-service promises in backlog §3.4
 * and §3.10 ({@code invalid_parameter}, {@code result_window_exceeded},
 * {@code city_not_found}). The shared exceptions carry generic codes
 * ({@code bad_request}, {@code not_found}); the web branches on these.
 */
public class SearchApiException extends ApiException {

    public static final String INVALID_PARAMETER = "invalid_parameter";
    public static final String RESULT_WINDOW_EXCEEDED = "result_window_exceeded";
    public static final String CITY_NOT_FOUND = "city_not_found";
    public static final String PLACE_NOT_FOUND = "place_not_found";

    public SearchApiException(HttpStatus status, String code, String message) {
        super(status, code, message);
    }

    public SearchApiException(HttpStatus status, String code, String message, List<FieldError> errors) {
        super(status, code, message, errors);
    }

    public static SearchApiException invalidParameter(String message) {
        return new SearchApiException(HttpStatus.BAD_REQUEST, INVALID_PARAMETER, message);
    }

    /** A 400 naming the field; the field error carries {@code invalid_parameter} too (§3.0.1). */
    public static SearchApiException invalidParameter(String field, String message) {
        return new SearchApiException(HttpStatus.BAD_REQUEST, INVALID_PARAMETER, message,
                List.of(new FieldError(field, INVALID_PARAMETER, message)));
    }

    public static SearchApiException resultWindowExceeded(String message) {
        return new SearchApiException(HttpStatus.BAD_REQUEST, RESULT_WINDOW_EXCEEDED, message);
    }

    public static SearchApiException cityNotFound(String city) {
        return new SearchApiException(HttpStatus.NOT_FOUND, CITY_NOT_FOUND, "No city called " + city);
    }

    /** An unknown city or locality on the stats and nearby endpoints (§3.12). */
    public static SearchApiException placeNotFound(String place) {
        return new SearchApiException(HttpStatus.NOT_FOUND, PLACE_NOT_FOUND, "No place called " + place);
    }
}
