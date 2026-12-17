package com.nivas.gateway;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * One cap on every request body at the edge (DEC-115 g), so a mistake in a
 * service's own intake limit can never again let a client stream an unbounded
 * body into memory. 10 MB by default ({@code NIVAS_EDGE_MAX_REQUEST_SIZE}):
 * every API body is JSON or a small form, and photos go straight to storage
 * through presigned links, never through the gateway.
 *
 * <p>A declared {@code Content-Length} over the cap is answered 413
 * {@code payload_too_large} before anything is read. A chunked body is counted
 * as the proxy reads it and cut off at the cap, with the same 413 when the
 * response is not yet committed.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    static final String CODE = "payload_too_large";
    static final String DETAIL = "The request body is too large";

    private final long maxBytes;

    public RequestSizeLimitFilter(@Value("${nivas.edge.max-request-size:10MB}") DataSize maxSize) {
        this.maxBytes = maxSize.toBytes();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > maxBytes) {
            EdgeProblems.write(response, HttpStatus.CONTENT_TOO_LARGE, CODE, DETAIL);
            return;
        }
        try {
            chain.doFilter(new Capped(request, maxBytes), response);
        } catch (IOException | ServletException | RuntimeException e) {
            if (!causedByCap(e)) {
                throw e;
            }
            if (!response.isCommitted()) {
                response.reset();
                EdgeProblems.write(response, HttpStatus.CONTENT_TOO_LARGE, CODE, DETAIL);
            }
        }
    }

    static boolean causedByCap(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof TooLarge) {
                return true;
            }
        }
        return false;
    }

    /** Thrown by the counting stream once the body passes the cap. */
    static final class TooLarge extends IOException {
        TooLarge() {
            super(DETAIL);
        }
    }

    private static final class Capped extends HttpServletRequestWrapper {

        private final long maxBytes;
        private ServletInputStream stream;

        Capped(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream = new Counting(super.getInputStream(), maxBytes);
            }
            return stream;
        }
    }

    private static final class Counting extends ServletInputStream {

        private final ServletInputStream delegate;
        private final long maxBytes;
        private long read;

        Counting(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        private void count(long n) throws TooLarge {
            if (n > 0) {
                read += n;
                if (read > maxBytes) {
                    throw new TooLarge();
                }
            }
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = delegate.read(buffer, offset, length);
            count(n);
            return n;
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            delegate.setReadListener(listener);
        }
    }
}
