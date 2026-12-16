package com.nivas.notification.email;

import java.util.Map;

/**
 * One rendered email. {@code toString} leaves the body out: it can hold a
 * reset link or a code.
 *
 * @param headers extra headers (List-Unsubscribe and List-Unsubscribe-Post), in order
 */
public record EmailContent(String subject, String html, String text, Map<String, String> headers) {

    @Override
    public String toString() {
        return "EmailContent[subject=" + subject + ", headers=" + headers.keySet() + "]";
    }
}
