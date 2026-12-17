package com.nivas.notification;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.FilterChain;

/** DEC-108 f (W3-QA1-BE3-1): personal answers are private and not stored, errors included. */
class PrivateNoStoreTest {

    private MockHttpServletResponse run(FilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new PrivateNoStore().doFilter(new MockHttpServletRequest("GET", "/api/v1/anything"), response, chain);
        return response;
    }

    @Test
    void anAnswerWithoutItsOwnCacheControlIsPrivateAndNotStored() throws Exception {
        MockHttpServletResponse written = run((request, response) -> {
            response.getWriter().write("{}");
            response.flushBuffer();
        });
        assertThat(written.isCommitted()).isTrue();
        assertThat(written.getHeaders("Cache-Control")).containsExactly("private, no-store");

        assertThat(run((request, response) -> ((jakarta.servlet.http.HttpServletResponse) response).setStatus(204))
                .getHeaders("Cache-Control")).containsExactly("private, no-store");
        assertThat(run((request, response) -> ((jakarta.servlet.http.HttpServletResponse) response).sendError(400))
                .getHeaders("Cache-Control")).containsExactly("private, no-store");
    }

    @Test
    void aControllersOwnChoiceStands() throws Exception {
        MockHttpServletResponse response = run((request, servletResponse) -> {
            ((jakarta.servlet.http.HttpServletResponse) servletResponse).setHeader("Cache-Control",
                    "max-age=300, public");
            servletResponse.getWriter().write("{}");
            servletResponse.flushBuffer();
        });
        assertThat(response.getHeaders("Cache-Control")).containsExactly("max-age=300, public");
    }
}
