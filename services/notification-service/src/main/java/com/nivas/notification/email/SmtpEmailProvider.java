package com.nivas.notification.email;

import java.io.UnsupportedEncodingException;
import java.lang.reflect.Method;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.provider.NotificationProvider;
import com.nivas.notification.provider.OutgoingMessage;
import com.nivas.notification.provider.PermanentDeliveryException;
import com.nivas.notification.template.OtpMasking;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.MimeMessage;

/**
 * Sends email over SMTP ({@code NIVAS_EMAIL_PROVIDER=smtp}, tech-design A5.1).
 *
 * <p>{@code Message-ID: <deliveryId@from-domain>}, so a message re-sent after a
 * lost acknowledgement is recognisable as the same one. A 5xx refusal is
 * permanent; 4xx, timeouts and connection failures are retried by the
 * dispatcher. Logs carry the delivery id, template and masked address only;
 * never the body or the SMTP credentials.
 */
public class SmtpEmailProvider implements NotificationProvider {

    private static final Logger log = LoggerFactory.getLogger(SmtpEmailProvider.class);

    private final JavaMailSenderImpl sender;
    private final EmailRenderer renderer;
    private final EmailProperties properties;

    public SmtpEmailProvider(JavaMailSenderImpl sender, EmailRenderer renderer, EmailProperties properties) {
        this.sender = sender;
        this.renderer = renderer;
        this.properties = properties;
    }

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.EMAIL;
    }

    @Override
    public void send(OutgoingMessage out) {
        EmailContent email = renderer.render(out.deliveryId(), out.template(), out.recipientId(), out.params());
        MimeMessage message = build(out, email);
        try {
            sender.send(message);
        } catch (MailAuthenticationException ex) {
            // Our credentials, not the message: retry, it may be fixed meanwhile.
            throw new IllegalStateException("SMTP authentication failed");
        } catch (MailParseException | MailPreparationException ex) {
            throw new PermanentDeliveryException("Email could not be built");
        } catch (MailException ex) {
            int code = smtpReturnCode(ex);
            if (code >= 500 && code < 600) {
                throw new PermanentDeliveryException("SMTP refused the message (" + code + ")");
            }
            throw new IllegalStateException(code > 0 ? "SMTP answered " + code : "SMTP unavailable: "
                    + ex.getClass().getSimpleName());
        }
        log.info("[EMAIL] delivery={} template={} to={} sent", out.deliveryId(), out.template(),
                OtpMasking.maskAddress(out.address()));
    }

    private MimeMessage build(OutgoingMessage out, EmailContent email) {
        try {
            MimeMessage message = new FixedIdMimeMessage(sender.getSession(),
                    "<" + out.deliveryId() + "@" + properties.fromDomain() + ">");
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(properties.from().trim(), "Nivas");
            if (properties.replyTo() != null && !properties.replyTo().isBlank()) {
                helper.setReplyTo(properties.replyTo().trim());
            }
            helper.setTo(out.address());
            helper.setSubject(email.subject());
            helper.setText(email.text(), email.html());
            for (var header : email.headers().entrySet()) {
                message.setHeader(header.getKey(), header.getValue());
            }
            return message;
        } catch (AddressException ex) {
            throw new PermanentDeliveryException("Not a valid email address");
        } catch (MessagingException | UnsupportedEncodingException ex) {
            throw new PermanentDeliveryException("Email could not be built");
        }
    }

    /** The SMTP reply code inside a send failure (Angus Mail's SMTP exceptions), or 0. */
    static int smtpReturnCode(Throwable failure) {
        java.util.Set<Throwable> seen = new java.util.HashSet<>();
        java.util.Deque<Throwable> todo = new java.util.ArrayDeque<>();
        todo.add(failure);
        if (failure instanceof org.springframework.mail.MailSendException send) {
            todo.addAll(send.getFailedMessages().values().stream().map(Throwable.class::cast).toList());
        }
        while (!todo.isEmpty()) {
            Throwable t = todo.poll();
            if (t == null || !seen.add(t)) {
                continue;
            }
            try {
                Method method = t.getClass().getMethod("getReturnCode");
                Object code = method.invoke(t);
                if (code instanceof Integer value && value > 0) {
                    return value;
                }
            } catch (ReflectiveOperationException ignored) {
                // not an SMTP exception
            }
            if (t.getCause() != null) {
                todo.add(t.getCause());
            }
            if (t instanceof MessagingException messaging && messaging.getNextException() != null) {
                todo.add(messaging.getNextException());
            }
        }
        return 0;
    }

    /** Keeps our Message-ID: {@code saveChanges()} would otherwise replace it. */
    static final class FixedIdMimeMessage extends MimeMessage {

        private final String messageId;

        FixedIdMimeMessage(Session session, String messageId) {
            super(session);
            this.messageId = messageId;
        }

        @Override
        protected void updateMessageID() throws MessagingException {
            setHeader("Message-ID", messageId);
        }
    }
}
