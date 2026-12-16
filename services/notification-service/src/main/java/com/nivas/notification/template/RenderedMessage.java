package com.nivas.notification.template;

/**
 * A message ready for a provider.
 *
 * @param title    email subject, push/in-app heading; unused by SMS
 * @param body     plain text, or HTML for EMAIL (parameters escaped)
 * @param link     where tapping the message should go, if anywhere
 * @param fallback true when the template was unknown and generic text was used
 */
public record RenderedMessage(String title, String body, String link, boolean fallback) {
}
