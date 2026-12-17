package com.nivas.users;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nivas.client.ServiceClients;

/**
 * identity-service's {@code GET /internal/users/{id}/phone-verification}
 * (DEC-108 b, shared with listing's report check): whether an account's phone
 * is verified now. Asked only when the replica says it is not, because the
 * replica trails a verification by up to a second.
 *
 * <p>Fails closed: an unknown account, an error, an open breaker or no answer
 * within {@link PhoneCheckProperties#timeout()} all read as "not verified".
 */
@Component
public class IdentityPhoneVerification {

    private static final Logger log = LoggerFactory.getLogger(IdentityPhoneVerification.class);
    private static final String IDENTITY = "identity";
    /** Its own breaker; a 404 is an answer and does not count towards opening it. */
    static final String BREAKER = "identity-phone";

    record PhoneVerification(UUID userId, boolean phoneVerified) {
    }

    private final ServiceClients clients;
    private final PhoneCheckProperties properties;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public IdentityPhoneVerification(ServiceClients clients, PhoneCheckProperties properties) {
        this.clients = clients;
        this.properties = properties;
    }

    /** True only when identity answers, in time, that the account's phone is verified. */
    public boolean verifiedNow(UUID userId) {
        try {
            return CompletableFuture.supplyAsync(() -> ask(userId), executor)
                    .get(properties.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ex) {
            log.warn("Could not ask identity whether user {} has a verified phone: {}", userId, ex.toString());
            return false;
        }
    }

    private boolean ask(UUID userId) {
        return clients.call(BREAKER, () -> clients.forService(IDENTITY).get()
                .uri("/internal/users/{id}/phone-verification", userId)
                .exchange((request, response) -> {
                    if (response.getStatusCode().value() == 404) {
                        return false;
                    }
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException("identity-service answered " + response.getStatusCode());
                    }
                    PhoneVerification answer = response.bodyTo(PhoneVerification.class);
                    return answer != null && userId.equals(answer.userId()) && answer.phoneVerified();
                }));
    }
}
