package com.nivas.common.exception;

import java.util.List;

import org.springframework.http.HttpStatus;

/**
 * Base for errors we deliberately surface to callers.
 *
 * <p>Carrying the status and a stable machine-readable {@code code} on the
 * exception keeps {@link com.nivas.common.GlobalExceptionHandler} free of a
 * growing {@code instanceof} ladder, and gives clients something to branch on
 * that is not the human-readable message.
 */
public abstract class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final List<FieldError> errors;

    protected ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, List.of());
    }

    /**
     * @param errors per-field problems, rendered as the same {@code errors}
     *               array a request-body validation failure carries
     */
    protected ApiException(HttpStatus status, String code, String message, List<FieldError> errors) {
        super(message);
        this.status = status;
        this.code = code;
        this.errors = List.copyOf(errors);
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    /** More top-level members for the problem body, such as {@code warnings}; none by default. */
    public java.util.Map<String, Object> getExtraProperties() {
        return java.util.Map.of();
    }

    public List<FieldError> getErrors() {
        return errors;
    }

    /**
     * One problem with one field, in the shape clients already parse:
     * {@code {field, code, message}}. {@code code} is the stable value a client
     * branches on (for example {@code unknown_city}); it is left out of the
     * response when null.
     */
    public record FieldError(String field, String code, String message) {

        /** A field error without a code. */
        public FieldError(String field, String message) {
            this(field, null, message);
        }
    }
}
