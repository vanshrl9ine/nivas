package com.nivas.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Errors the gateway makes itself, in the same problem+json shape, with the
 * same fields and a stable {@code code}, as a blocked internal path and as
 * every service's own errors. Without this they were Spring's default bodies.
 */
@RestControllerAdvice
class EdgeErrors {

    private static final Logger log = LoggerFactory.getLogger(EdgeErrors.class);

    /** A path that no route matches. */
    @ExceptionHandler({ NoResourceFoundException.class, NoHandlerFoundException.class })
    ResponseEntity<ProblemDetail> noRoute() {
        return respond(EdgeProblems.of(HttpStatus.NOT_FOUND, "not_found", "No such endpoint"));
    }

    /**
     * Anything else: Spring MVC's own client errors keep their status; a
     * service that cannot be reached is a 502, never a stack trace.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> other(Exception ex) {
        if (ex instanceof ErrorResponse response) {
            HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
            if (status != null && status.is4xxClientError()) {
                return respond(EdgeProblems.of(status, "request_rejected", status.getReasonPhrase()));
            }
        }
        if (RequestSizeLimitFilter.causedByCap(ex)) {
            // The body passed the edge cap while it was being proxied (DEC-115 g).
            return respond(EdgeProblems.of(HttpStatus.CONTENT_TOO_LARGE, RequestSizeLimitFilter.CODE,
                    RequestSizeLimitFilter.DETAIL));
        }
        if (isUpstreamFailure(ex)) {
            log.warn("Upstream service unreachable: {}", ex.toString());
            return respond(EdgeProblems.of(HttpStatus.BAD_GATEWAY, "upstream_unavailable",
                    "The service is temporarily unavailable"));
        }
        log.error("Unhandled exception at the edge", ex);
        return respond(EdgeProblems.of(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error",
                "Something went wrong on our side"));
    }

    private static boolean isUpstreamFailure(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.io.IOException
                    || t instanceof org.springframework.web.client.ResourceAccessException) {
                return true;
            }
        }
        return false;
    }

    private static ResponseEntity<ProblemDetail> respond(ProblemDetail problem) {
        return ResponseEntity.status(problem.getStatus()).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
