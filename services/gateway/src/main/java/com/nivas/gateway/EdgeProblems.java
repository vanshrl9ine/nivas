package com.nivas.gateway;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;

import jakarta.servlet.http.HttpServletResponse;

/**
 * The one shape every error made by the gateway itself has, the same as the
 * services' (backlog §3.0.1): {@code type, title, status, detail, code,
 * timestamp}. The website branches on {@code code} only.
 */
final class EdgeProblems {

    static final URI BLANK_TYPE = URI.create("about:blank");

    private EdgeProblems() {
    }

    static ProblemDetail of(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(BLANK_TYPE);
        problem.setTitle(status.getReasonPhrase());
        problem.setProperty("code", code);
        problem.setProperty("timestamp", Instant.now().toString());
        return problem;
    }

    /** Writes a problem straight to the servlet response (filters run before MVC). */
    static void write(HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        // Every value here is a constant chosen by the gateway, never request
        // input, so plain formatting cannot produce broken JSON.
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + status.getReasonPhrase()
                + "\",\"status\":" + status.value() + ",\"detail\":\"" + detail + "\",\"code\":\"" + code
                + "\",\"timestamp\":\"" + Instant.now() + "\"}");
    }
}
