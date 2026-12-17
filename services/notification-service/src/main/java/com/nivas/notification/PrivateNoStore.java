package com.nivas.notification;

import java.io.IOException;

import org.springframework.http.HttpHeaders;
import org.springframework.security.web.util.OnCommittedResponseWrapper;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Every answer of this service is about one person (their account, leads,
 * saved searches or inbox), so each one says {@code Cache-Control: private,
 * no-store} (DEC-108 f, W3-QA1-BE3-1): no shared cache or CDN may keep it, and
 * neither may the browser. Spring Security's default lacks {@code private}.
 *
 * <p>Set only when the response has no {@code Cache-Control} of its own, at the
 * moment it is committed (or when the request ends with nothing written), so a
 * controller's own choice, such as the public JWK set's {@code max-age}, stands,
 * and error answers are covered too. Registered after the security filters, so
 * it runs first on the way out and the security default then stays out.
 */
@Component
public class PrivateNoStore extends OncePerRequestFilter {

    static final String VALUE = "private, no-store";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        OnCommittedResponseWrapper wrapped = new OnCommittedResponseWrapper(response) {
            @Override
            protected void onResponseCommitted() {
                setIfAbsent(response);
            }
        };
        chain.doFilter(request, wrapped);
        if (!response.isCommitted()) {
            setIfAbsent(response);
        }
    }

    private static void setIfAbsent(HttpServletResponse response) {
        if (!response.containsHeader(HttpHeaders.CACHE_CONTROL)) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, VALUE);
        }
    }
}
