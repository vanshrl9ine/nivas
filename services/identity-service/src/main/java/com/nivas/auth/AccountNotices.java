package com.nivas.auth;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.nivas.auth.domain.User;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

/**
 * The account messages identity-service sends (BE3-16, F-32 §A6.12): welcome,
 * email confirmation, and the security notices for a changed password, email or
 * phone. Recorded in the caller's transaction, so a message goes out only if
 * the change it describes commits.
 *
 * <p>Security notices go to the account's confirmed email when it has one, and
 * to the in-app inbox otherwise (SMS is for codes and new leads only at launch).
 */
@Component
public class AccountNotices {

    static final String WELCOME = "auth.welcome";
    static final String EMAIL_VERIFY = "auth.email_verify";
    static final String PASSWORD_CHANGED = "auth.password_changed";
    static final String CONTACT_CHANGED = "auth.contact_changed";
    /** The web page that POSTs the token after a click (DEC-16); never changes state on GET. */
    static final String VERIFY_PAGE = "/account/verify-email?t=";

    private final OutboxRecorder outbox;
    private final Clock clock;

    public AccountNotices(OutboxRecorder outbox, Clock clock) {
        this.outbox = outbox;
        this.clock = clock;
    }

    /** To a new account: by email when it registered with one, else in-app. */
    public void welcome(User user) {
        boolean email = user.getEmail() != null;
        send("welcome:" + user.getId(), WELCOME, user.getId(), email ? user.getEmail() : null,
                email ? "EMAIL" : "IN_APP", Map.of());
    }

    /** The confirmation link, to the address being confirmed (not yet the account's). */
    public void confirmEmail(User user, UUID tokenId, String address, String token, long expiresInMinutes) {
        send("email-verify:" + tokenId, EMAIL_VERIFY, user.getId(), address, "EMAIL",
                Map.of("token", token, "url", VERIFY_PAGE + token,
                        "expiresInMinutes", Long.toString(expiresInMinutes)));
    }

    public void passwordChanged(User user) {
        security("password-changed:", PASSWORD_CHANGED, user, user.getEmail(), user.isEmailVerified(), Map.of());
    }

    /**
     * @param field          what changed, as the message says it: "email address" or "mobile number"
     * @param previousEmail  where to send it when the email itself changed (the old address); else null
     */
    public void contactChanged(User user, String field, String previousEmail) {
        String to = previousEmail != null ? previousEmail : user.getEmail();
        boolean confirmed = previousEmail != null || user.isEmailVerified();
        security("contact-changed:" + field.replace(' ', '-') + ":", CONTACT_CHANGED, user, to, confirmed,
                Map.of("field", field));
    }

    private void security(String keyPrefix, String template, User user, String email, boolean confirmed,
            Map<String, String> params) {
        boolean byEmail = email != null && confirmed;
        send(keyPrefix + user.getId() + ":" + clock.millis(), template, user.getId(), byEmail ? email : null,
                byEmail ? "EMAIL" : "IN_APP", params);
    }

    private void send(String dedupeKey, String template, UUID userId, String address, String channel,
            Map<String, String> params) {
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, userId.toString(), 0,
                new NotificationRequested(dedupeKey, template, userId, address, channel, params));
    }
}
