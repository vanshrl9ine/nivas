package com.nivas.users;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;

/** Keeps {@link UserContacts} in step with identity's {@code nivas.user.v1}. */
@Component
public class UserContactsListener {

    static final String CONSUMER = "user-contacts";

    private static final Logger log = LoggerFactory.getLogger(UserContactsListener.class);

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final UserContacts contacts;

    public UserContactsListener(EventCodec codec, InboxGuard inbox, UserContacts contacts) {
        this.codec = codec;
        this.inbox = inbox;
        this.contacts = contacts;
    }

    @KafkaListener(topics = Topics.USER, groupId = "lead-service.user-contacts")
    @Transactional
    public void onUser(String message) {
        EventEnvelope event = codec.read(message);
        if (!inbox.firstDelivery(event.eventId(), CONSUMER)) {
            return;
        }
        UserChanged user = codec.payload(event, UserChanged.class);
        if (user.userId() == null) {
            throw new EventCodec.MalformedEventException("User event without a user id", null);
        }
        if (!contacts.apply(user, event.aggregateVersion())) {
            log.debug("Ignored user {} v{}: replica already as new", user.userId(), event.aggregateVersion());
        }
    }
}
