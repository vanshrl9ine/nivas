package com.nivas.review;

import java.time.Clock;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.messaging.EventCodec;
import com.nivas.messaging.InboxGuard;

/**
 * Keeps {@code reviewer_names} current from identity-service's user events.
 *
 * <p>Every user, not only those who have reviewed: a first review must show a
 * name immediately, and a row per user is a few bytes.
 */
@Component
public class ReviewerNameListener {

    private final EventCodec codec;
    private final InboxGuard inbox;
    private final ReviewerNameRepository names;
    private final Clock clock;

    public ReviewerNameListener(EventCodec codec, InboxGuard inbox, ReviewerNameRepository names, Clock clock) {
        this.codec = codec;
        this.inbox = inbox;
        this.names = names;
        this.clock = clock;
    }

    @KafkaListener(topics = Topics.USER, groupId = "engagement-service.reviewer-names")
    @Transactional
    public void onUser(String message) {
        EventEnvelope event = codec.read(message);
        if (!inbox.firstDelivery(event.eventId(), "reviewer-names")) {
            return;
        }
        UserChanged user = codec.payload(event, UserChanged.class);
        if (user.userId() == null) {
            return;
        }
        ReviewerName name = names.findById(user.userId()).orElseGet(() -> new ReviewerName(user.userId()));
        if (name.apply(user.fullName(), event.aggregateVersion(), clock.instant())) {
            names.save(name);
        }
    }
}
