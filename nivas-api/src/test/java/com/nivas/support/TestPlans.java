package com.nivas.support;

import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.auth.UserRepository;
import com.nivas.billing.SalesPackageRepository;
import com.nivas.billing.SubscriptionRepository;
import com.nivas.billing.domain.SalesPackage;
import com.nivas.billing.domain.Subscription;
import com.nivas.billing.domain.SubscriptionStatus;

/**
 * Grants a test user enough listing quota to be interesting.
 *
 * <p>Exists because the free plan allows exactly one live listing, which is the
 * correct product rule and makes any test needing two listings fail. Rather than
 * weakening the rule for tests — which would leave it untested in the one place
 * it is enforced — tests that need headroom ask for it explicitly here.
 *
 * <p>Grants the entitlement directly rather than going through checkout. The
 * payment path has its own tests; a search test should not have to buy anything.
 */
@Component
public class TestPlans {

    private final SubscriptionRepository subscriptionRepository;
    private final SalesPackageRepository packageRepository;
    private final UserRepository userRepository;

    public TestPlans(SubscriptionRepository subscriptionRepository,
            SalesPackageRepository packageRepository, UserRepository userRepository) {
        this.subscriptionRepository = subscriptionRepository;
        this.packageRepository = packageRepository;
        this.userRepository = userRepository;
    }

    /** Puts the user on the 25-listing pack. */
    @Transactional
    public void grantGenerousQuota(UUID userId) {
        SalesPackage pack = packageRepository.findByCodeAndActiveTrue("LISTING_25").orElseThrow();

        // Retire anything already active and flush before inserting: only one
        // ACTIVE row per user is permitted, and Hibernate runs inserts before
        // updates within a flush.
        subscriptionRepository.findByUserIdAndStatus(userId, SubscriptionStatus.ACTIVE)
                .ifPresent(existing -> {
                    existing.expire();
                    subscriptionRepository.saveAndFlush(existing);
                });

        subscriptionRepository.saveAndFlush(
                new Subscription(userRepository.getReferenceById(userId), pack, null));
    }
}
