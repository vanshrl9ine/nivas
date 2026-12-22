package com.nivas.users;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.nivas.contracts.events.EventEnvelope;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.messaging.EventCodec;
import com.nivas.shortlist.RecentlyViewedService;

/**
 * Deletes a person's saved data when they delete their account (F-31). An admin
 * deactivation ({@code enabled=false} alone) deletes nothing.
 *
 * <p>No inbox: deleting again changes nothing. The Redis trail is cleared after
 * the deletion has committed (see {@code ListingViewListener}); if that fails,
 * the record is retried from the start. One that still fails is parked on the
 * DLT, and a user republish repairs it (docs/runbooks/launch-backfill.md).
 */
@Component
public class DeletedUserListener {

    private static final Logger log = LoggerFactory.getLogger(DeletedUserListener.class);

    private final EventCodec codec;
    private final DeletedUsers deletedUsers;
    private final RecentlyViewedService recentlyViewed;

    public DeletedUserListener(EventCodec codec, DeletedUsers deletedUsers, RecentlyViewedService recentlyViewed) {
        this.codec = codec;
        this.deletedUsers = deletedUsers;
        this.recentlyViewed = recentlyViewed;
    }

    @KafkaListener(topics = Topics.USER, groupId = "engagement-service.deleted-users")
    public void onUser(String message) {
        EventEnvelope event = codec.read(message);
        UserChanged user = codec.payload(event, UserChanged.class);
        if (user.userId() == null || !user.deleted()) {
            return;
        }
        deletedUsers.erase(user.userId());
        recentlyViewed.clearForUser(user.userId());
        log.info("Deleted the saved data of user {}", user.userId());
    }
}
