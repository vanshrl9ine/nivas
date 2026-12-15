package com.nivas.contracts.events;

import java.util.Map;
import java.util.UUID;

/**
 * A request to tell someone something.
 *
 * <p>Producers name a template and pass parameters; notification-service owns
 * wording, channel choice, preferences, retries and the delivery log. That keeps
 * "how do we phrase the OTP SMS" out of otp-service, and lets every message be
 * audited in one place.
 *
 * @param dedupeKey   producers set this so a retried request is delivered once,
 *                    e.g. {@code lead:<leadId>:owner}
 * @param recipientId the user to notify, when there is one
 * @param address     an explicit email or phone, for recipients who are not
 *                    (yet) users — an OTP to a number being verified
 * @param channel     EMAIL, SMS or IN_APP; null lets the service decide
 */
public record NotificationRequested(
        String dedupeKey,
        String template,
        UUID recipientId,
        String address,
        String channel,
        Map<String, String> params) {
}
