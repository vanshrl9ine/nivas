package com.nivas.notification.whatsapp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Guards the WhatsApp status webhook before anything reads its body (review
 * B3-W3-1, the same defence as monetization's payment webhook):
 * <ul>
 *   <li>while WhatsApp is off, or no app secret is set, the answer is 401 at
 *       once and the body is never read: no delivery could be signed;</li>
 *   <li>a body larger than {@code nivas.whatsapp.webhook-max-bytes} (64 KB) is
 *       413, whether it declares its length or is sent chunked: at most that
 *       many bytes plus one are ever read.</li>
 * </ul>
 * Registered ahead of every other filter for every path
 * ({@link WhatsAppConfiguration}), and it decides on the <em>decoded</em> path,
 * as Spring MVC and Spring Security do: {@code /whatsapp/%77ebhook} is the
 * webhook too (RC-BE-SECURITY-1, DEC-115 a). The raw request URI is never
 * compared. A request it passed carries {@link #CHECKED}; the controller
 * refuses one without it, unread.
 */
public class WhatsAppWebhookIntakeFilter extends OncePerRequestFilter {

    /** Request attribute: this filter checked the request and bounded its body. */
    public static final String CHECKED = WhatsAppWebhookIntakeFilter.class.getName() + ".CHECKED";

    /** Decodes the path and drops {@code ;params}, like the MVC and Security matchers. */
    private static final UrlPathHelper PATHS = new UrlPathHelper();

    static {
        PATHS.setUrlDecode(true);
        PATHS.setRemoveSemicolonContent(true);
    }

    private final WhatsAppProperties properties;

    public WhatsAppWebhookIntakeFilter(WhatsAppProperties properties) {
        this.properties = properties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !isWebhook(request);
    }

    /**
     * The decoded path within the application, compared ignoring case and any
     * trailing slashes: guarding a near miss costs nothing, missing a variant
     * the router accepts would let an unbounded body through.
     */
    static boolean isWebhook(HttpServletRequest request) {
        String path = PATHS.getPathWithinApplication(request);
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return WhatsAppWebhookController.PATH.equalsIgnoreCase(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!properties.acceptsWebhooks()) {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            return;
        }
        int max = properties.webhookMaxBytes();
        if (request.getContentLengthLong() > max) {
            tooLarge(response, max);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(max + 1);
        if (body.length > max) {
            tooLarge(response, max);
            return;
        }
        request.setAttribute(CHECKED, Boolean.TRUE);
        chain.doFilter(new CachedBody(request, body), response);
    }

    private static void tooLarge(HttpServletResponse response, int max) throws IOException {
        HttpStatus status = HttpStatus.CONTENT_TOO_LARGE;
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + status.getReasonPhrase()
                + "\",\"status\":" + status.value() + ",\"detail\":\"A webhook body may be at most " + max
                + " bytes\",\"code\":\"payload_too_large\"}");
    }

    /** The request with its already-read (bounded) body, so the controller reads the same bytes. */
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
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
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
