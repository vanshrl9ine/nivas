package com.nivas.billing.lifecycle;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.BillingService;
import com.nivas.billing.domain.Subscription;
import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.NotificationRequested;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.OutboxRecorder;

/**
 * The billing lifecycle notices (BE2-22, F-32, §3.17.4): a plan about to end,
 * a full listing quota, a boost that started, a boost that ended.
 *
 * <p>Each notice is keyed by what it is about, and the key is recorded in
 * {@code billing_notices} in the same transaction as the outbox request: a
 * notice is requested once however often the job that finds it runs, on
 * however many replicas. The key is also the notification's dedupe key. Params
 * carry no seeker data; listing links use the listing's id and public ref.
 */
@Service
public class BillingNotices {

    public static final String PLAN_EXPIRING = "billing.plan_expiring";
    public static final String QUOTA_REACHED = "billing.quota_reached";
    public static final String BOOST_STARTED = "billing.boost_started";
    public static final String BOOST_ENDED = "billing.boost_ended";

    private static final Logger log = LoggerFactory.getLogger(BillingNotices.class);

    private final JdbcClient jdbc;
    private final OutboxRecorder outbox;
    private final BillingService billing;

    public BillingNotices(JdbcClient jdbc, OutboxRecorder outbox, BillingService billing) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.billing = billing;
    }

    /**
     * Requests one notice about everything the keys name, unless every key
     * was already used.
     *
     * @return true when the notice was requested now
     */
    @Transactional
    public boolean send(List<String> keys, String template, UUID userId, Map<String, String> params) {
        int fresh = 0;
        for (String key : keys) {
            fresh += jdbc.sql("""
                    INSERT INTO billing_notices (notice_key, template, user_id) VALUES (:key, :template, :user)
                    ON CONFLICT (notice_key) DO NOTHING
                    """)
                    .param("key", key)
                    .param("template", template)
                    .param("user", userId)
                    .update();
        }
        if (fresh == 0) {
            return false;
        }
        outbox.record(Topics.NOTIFICATION, EventTypes.NOTIFICATION_REQUESTED, userId.toString(), 0,
                new NotificationRequested(keys.getFirst(), template, userId, null, null, params));
        log.info("Requested {} for user {} ({})", template, userId, keys.getFirst());
        return true;
    }

    /**
     * {@code billing.quota_reached} when a listing that just went live used
     * the last listing slot of a paid plan. Once per plan period: the key is
     * the subscription, so going under and back over the quota on the same
     * plan does not repeat it. Not for the free tier, whose single listing
     * would otherwise earn every new seller an upsell mail the moment their
     * first home goes live; the posting form already says where the limit is.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void quotaReachedIfFull(UUID ownerId) {
        Subscription plan = billing.currentSubscription(ownerId);
        if (plan.getSalesPackage().isFree()) {
            return;
        }
        BillingService.Quota quota = billing.listingQuota(ownerId);
        if (quota.used() < quota.allowed()) {
            return;
        }
        send(List.of("quota_reached:" + plan.getId()), QUOTA_REACHED, ownerId,
                Map.of("packageName", plan.getSalesPackage().getName(),
                        "packageCode", plan.getSalesPackage().getCode(),
                        "listingsAllowed", String.valueOf(quota.allowed()),
                        "url", "/pricing"));
    }
}
