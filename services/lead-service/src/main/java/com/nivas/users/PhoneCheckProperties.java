package com.nivas.users;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How long a "phone verified" decision may wait on identity (DEC-108 b).
 *
 * @param timeout     the whole identity call, token included; past it the answer is "not verified"
 * @param replicaWait after identity says verified, how long to wait for the replica to bring the number
 * @param pollInterval how often the replica is read while waiting
 */
@ConfigurationProperties(prefix = "nivas.lead.phone-check")
public record PhoneCheckProperties(Duration timeout, Duration replicaWait, Duration pollInterval) {

    public PhoneCheckProperties {
        timeout = timeout == null ? Duration.ofSeconds(1) : timeout;
        replicaWait = replicaWait == null ? Duration.ofSeconds(2) : replicaWait;
        pollInterval = pollInterval == null ? Duration.ofMillis(100) : pollInterval;
    }
}
