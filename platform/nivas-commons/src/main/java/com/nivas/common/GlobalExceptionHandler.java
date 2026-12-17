package com.nivas.common;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.RateLimitExceededException;

import jakarta.validation.ConstraintViolationException;

/**
 * Translates everything that escapes a controller into RFC 9457 problem details.
 *
 * <p>Two rules drive this class. First, a client should never have to parse a
 * message string to react to an error, so every response carries a stable
 * {@code code}. Second, an unexpected exception must not leak internals: we log
 * the cause with the trace id and return a generic body.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final URI BLANK_TYPE = URI.create("about:blank");

    /** Hibernate's "no such attribute" errors, by name: JPA is optional in this library. */
    private static final java.util.Set<String> UNKNOWN_PATH_EXCEPTIONS = java.util.Set.of(
            "org.hibernate.query.sqm.UnknownPathException",
            "org.hibernate.query.sqm.PathElementException");

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> handleApiException(ApiException ex) {
        ProblemDetail problem = problem(ex.getStatus(), ex.getMessage(), ex.getCode());
        if (!ex.getErrors().isEmpty()) {
            problem.setProperty("errors", ex.getErrors().stream().map(GlobalExceptionHandler::fieldError).toList());
        }
        ex.getExtraProperties().forEach(problem::setProperty);

        HttpHeaders headers = new HttpHeaders();
        if (ex instanceof RateLimitExceededException rateLimited) {
            headers.add(HttpHeaders.RETRY_AFTER, String.valueOf(rateLimited.getRetryAfter().toSeconds()));
        }
        return new ResponseEntity<>(problem, headers, ex.getStatus());
    }

    private static Map<String, String> fieldError(ApiException.FieldError error) {
        Map<String, String> rendered = new java.util.LinkedHashMap<>();
        rendered.put("field", error.field());
        if (error.code() != null) {
            rendered.put("code", error.code());
        }
        rendered.put("message", error.message());
        return rendered;
    }

    /** Bean-validation failures on {@code @RequestBody} arguments. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleInvalidBody(MethodArgumentNotValidException ex) {
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(fieldError -> Map.of(
                        "field", fieldError.getField(),
                        // A value that could not even be converted (page=abc on a
                        // query object) carries the converter's internals as its
                        // message; the caller only needs to know which field.
                        "message", fieldError.isBindingFailure() || fieldError.getDefaultMessage() == null
                                ? "is invalid" : fieldError.getDefaultMessage()))
                .toList();

        ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, "Request validation failed", "validation_failed");
        problem.setProperty("errors", errors);
        return problem;
    }

    /** Validation on {@code @RequestParam} / {@code @PathVariable} arguments. */
    @ExceptionHandler({ HandlerMethodValidationException.class, ConstraintViolationException.class })
    public ProblemDetail handleInvalidParameters(Exception ex) {
        return problem(HttpStatus.BAD_REQUEST, "Request validation failed", "validation_failed");
    }

    /**
     * A unique or check constraint fired. The DB is the last line of defence and
     * it is expected to reject things the service layer already tried to catch,
     * so this is a 409 rather than a 500 — but it is still worth logging.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleIntegrityViolation(DataIntegrityViolationException ex) {
        // SQLState class 22 is a value the column cannot hold (numeric overflow,
        // string too long, bad date): the request's fault, not a conflict. It
        // means a bean-validation rule is missing, so it is logged all the same.
        if (sqlStateClass(ex).equals("22")) {
            log.warn("Database rejected a value that validation let through", ex);
            return problem(HttpStatus.BAD_REQUEST, "A value is out of range or too long", "invalid_value");
        }
        log.warn("Database constraint rejected a write", ex);
        return problem(HttpStatus.CONFLICT, "The request conflicts with existing data", "constraint_violation");
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ProblemDetail handleOptimisticLock(OptimisticLockingFailureException ex) {
        return problem(HttpStatus.CONFLICT,
                "This record was modified by someone else. Reload it and try again.", "stale_write");
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ProblemDetail handleAccessDenied(AccessDeniedException ex) {
        return problem(HttpStatus.FORBIDDEN, "You do not have access to this resource", "forbidden");
    }

    @ExceptionHandler(AuthenticationException.class)
    public ProblemDetail handleAuthentication(AuthenticationException ex) {
        // A sign-in attempt that was refused (wrong password or code, disabled
        // account) says why, in the words the service chose; those messages are
        // written not to reveal whether an account exists. Anything else is a
        // request that simply was not authenticated.
        if (ex instanceof org.springframework.security.authentication.BadCredentialsException
                || ex instanceof org.springframework.security.authentication.DisabledException) {
            return problem(HttpStatus.UNAUTHORIZED, ex.getMessage(), "invalid_credentials");
        }
        return problem(HttpStatus.UNAUTHORIZED, "Authentication is required", "unauthenticated");
    }

    /** Unparseable JSON, a wrong type, a missing body: the client's mistake, not ours. */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ProblemDetail handleUnreadableBody(org.springframework.http.converter.HttpMessageNotReadableException ex) {
        return problem(HttpStatus.BAD_REQUEST, "The request body could not be read", "malformed_body");
    }

    /**
     * A path or query value that cannot be converted: {@code /properties/abc},
     * {@code ?status=FOO}, {@code ?days=abc}. Names the parameter and what it
     * should have been, never the converter's stack of internals.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ProblemDetail handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return problem(HttpStatus.BAD_REQUEST, describeMismatch(ex.getName(), ex.getRequiredType()),
                "invalid_parameter");
    }

    /** {@code ?sort=bogus} on a Spring Data derived query. */
    @ExceptionHandler(PropertyReferenceException.class)
    public ProblemDetail handleUnknownSortProperty(PropertyReferenceException ex) {
        return problem(HttpStatus.BAD_REQUEST, "Cannot sort by '" + ex.getPropertyName() + "'", "invalid_sort");
    }

    /**
     * {@code ?sort=bogus} on a hand-written JPQL query: Hibernate cannot resolve
     * the path, and Spring wraps that as API misuse. Any other misuse is a bug
     * on our side and stays a 500.
     */
    @ExceptionHandler(InvalidDataAccessApiUsageException.class)
    public ProblemDetail handleDataAccessMisuse(InvalidDataAccessApiUsageException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (UNKNOWN_PATH_EXCEPTIONS.contains(cause.getClass().getName())) {
                return problem(HttpStatus.BAD_REQUEST, "Cannot sort by a property that does not exist",
                        "invalid_sort");
            }
        }
        return handleUnexpected(ex);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        // Spring MVC's own exceptions (unknown path, wrong method, missing
        // parameter, ...) already know their status. Without this the catch-all
        // turned every one of them into a 500 and an error log.
        if (ex instanceof org.springframework.web.ErrorResponse response) {
            HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
            if (status != null && status.is4xxClientError()) {
                return problem(status, response.getBody().getDetail() == null ? status.getReasonPhrase()
                        : response.getBody().getDetail(), "request_rejected");
            }
        }
        log.error("Unhandled exception", ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong on our side", "internal_error");
    }

    private static String describeMismatch(String name, Class<?> type) {
        if (type == null) {
            return "'" + name + "' is not valid";
        }
        if (java.util.Collection.class.isAssignableFrom(type) || type.isArray()) {
            return "'" + name + "' contains a value that is not valid";
        }
        if (type.isEnum()) {
            return "'" + name + "' must be one of " + java.util.Arrays.stream(type.getEnumConstants())
                    .map(Object::toString).collect(java.util.stream.Collectors.joining(", "));
        }
        if (type == java.util.UUID.class) {
            return "'" + name + "' is not a valid UUID";
        }
        if (Number.class.isAssignableFrom(type) || (type.isPrimitive() && type != boolean.class)) {
            return "'" + name + "' is not a valid number";
        }
        return "'" + name + "' is not a valid " + type.getSimpleName();
    }

    private static ProblemDetail problem(HttpStatus status, String detail, String code) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(BLANK_TYPE);
        problem.setTitle(status.getReasonPhrase());

        Map<String, Object> extras = new LinkedHashMap<>();
        extras.put("code", code);
        extras.put("timestamp", Instant.now().toString());
        extras.forEach(problem::setProperty);
        return problem;
    }

    private static String sqlStateClass(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().length() >= 2) {
                return sql.getSQLState().substring(0, 2);
            }
        }
        return "";
    }
}
