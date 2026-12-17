package com.nivas.billing.webhook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.http.server.RequestPath;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.config.PaymentProperties;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Guards the payment webhook before its body is parsed (BE2-08): an address
 * past its allowance of bad signatures gets 429, and a body larger than
 * {@code nivas.payments.webhook-max-bytes} gets 413 whether or not it declares
 * its length. Neither is read further or stored.
 *
 * <p>The path is matched the way Spring MVC and Spring Security match it, on
 * the decoded path within the application (RC-BE-SECURITY-2): a raw-URI
 * comparison let {@code /api/v1/payments/%77ebhook} reach the controller
 * without the cap or the client address. The controller also refuses any
 * request this filter has not passed ({@link #CLIENT_IP} unset).
 */
@Component
public class WebhookIntakeFilter extends OncePerRequestFilter {

    public static final String PATH = "/api/v1/payments/webhook";
    /** The client address, for the controller to count a rejection against. */
    public static final String CLIENT_IP = WebhookIntakeFilter.class.getName() + ".ip";

    /** Parsed by the same parser Spring MVC uses for {@code @PostMapping}, so both match the same requests. */
    private static final PathPattern PATTERN = PathPatternParser.defaultInstance.parse(PATH);

    private final PaymentProperties properties;
    private final RejectedWebhookLimiter limiter;

    public WebhookIntakeFilter(PaymentProperties properties, RejectedWebhookLimiter limiter) {
        this.properties = properties;
        this.limiter = limiter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !isWebhookPath(request);
    }

    /**
     * Whether the request's decoded path within the application is the
     * webhook path: percent-encoding and {@code ;} parameters are resolved as
     * the handler mapping resolves them.
     */
    static boolean isWebhookPath(HttpServletRequest request) {
        RequestPath path = RequestPath.parse(request.getRequestURI(), request.getContextPath());
        return PATTERN.matches(path.pathWithinApplication());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String ip = RateLimitSubject.clientIp(request);
        if (limiter.blocked(ip)) {
            response.setHeader(HttpHeaders.RETRY_AFTER, "60");
            problem(response, HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                    "Too many deliveries with a bad signature from this address");
            return;
        }
        int max = properties.webhookMaxBytes();
        if (request.getContentLengthLong() > max) {
            problem(response, HttpStatus.CONTENT_TOO_LARGE, "payload_too_large",
                    "A webhook body may be at most " + max + " bytes");
            return;
        }
        byte[] body = request.getInputStream().readNBytes(max + 1);
        if (body.length > max) {
            problem(response, HttpStatus.CONTENT_TOO_LARGE, "payload_too_large",
                    "A webhook body may be at most " + max + " bytes");
            return;
        }
        request.setAttribute(CLIENT_IP, ip);
        chain.doFilter(new CachedBody(request, body), response);
    }

    private static void problem(HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + status.getReasonPhrase()
                + "\",\"status\":" + status.value() + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}");
    }

    /** The request with its already-read body, so the controller reads the same bytes. */
    private static final class CachedBody extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBody(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            InputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() throws IOException {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    return in.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return available() == 0;
                }

                @Override
                public int available() {
                    try {
                        return in.available();
                    } catch (IOException ex) {
                        return 0;
                    }
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }
            };
        }

        @Override
        public java.io.BufferedReader getReader() {
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(),
                    StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
