package com.nivas.billing;

import org.springframework.data.jpa.repository.JpaRepository;

import com.nivas.billing.domain.PaymentEvent;

public interface PaymentEventRepository extends JpaRepository<PaymentEvent, Long> {

    /**
     * The idempotency check for webhooks: has a verified delivery of this event
     * been recorded? Unverified ones do not count (V4).
     *
     * <p>Backed by a partial unique index, so this is an optimisation rather
     * than the guarantee — a concurrent redelivery is caught by the database.
     */
    boolean existsByGatewayAndEventIdAndSignatureValidTrue(String gateway, String eventId);
}
