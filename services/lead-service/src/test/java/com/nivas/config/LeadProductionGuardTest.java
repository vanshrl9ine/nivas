package com.nivas.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class LeadProductionGuardTest {

    private static MockEnvironment production() {
        return new MockEnvironment().withProperty("NIVAS_ENV", "production")
                .withProperty("nivas.services.listing", "http://listing-service:8082")
                .withProperty("nivas.services.otp", "http://otp-service:8089")
                .withProperty("nivas.services.identity", "https://identity.internal.nivas.in");
    }

    @Test
    void productionWithEveryServiceElsewhereStarts() {
        assertThat(LeadProductionGuard.check(production())).isEmpty();
    }

    @Test
    void productionRefusesAServiceUrlOnThisMachineAndNamesTheVariableNotTheValue() {
        MockEnvironment env = production().withProperty("nivas.services.identity", "http://localhost:8081")
                .withProperty("nivas.services.otp", "http://127.0.0.1:8089");

        assertThat(LeadProductionGuard.check(env)).containsExactly(
                "nivas.services.identity (NIVAS_IDENTITY_URL) points at this machine; set it to the service's address",
                "nivas.services.otp (NIVAS_OTP_URL) points at this machine; set it to the service's address");
        assertThatThrownBy(() -> new LeadProductionGuard().postProcessEnvironment(env, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("NIVAS_IDENTITY_URL")
                .hasMessageNotContaining("8081");
    }

    @Test
    void theDefaultFromAPlaceholderIsCaughtToo() {
        MockEnvironment env = production().withProperty("nivas.services.identity",
                "${NIVAS_IDENTITY_URL:http://localhost:8081}");

        assertThat(LeadProductionGuard.check(env)).singleElement().asString().contains("NIVAS_IDENTITY_URL");
    }

    @Test
    void nivasEnvMaySayProductionInAnyCase() {
        MockEnvironment env = production().withProperty("NIVAS_ENV", " Production ")
                .withProperty("nivas.services.listing", "http://LOCALHOST:8082");

        assertThat(LeadProductionGuard.check(env)).singleElement().asString().contains("NIVAS_LISTING_URL");
    }

    @Test
    void outsideProductionLocalhostIsFine() {
        for (String nivasEnv : new String[] { "local", "test", "ci", "staging" }) {
            MockEnvironment env = production().withProperty("NIVAS_ENV", nivasEnv)
                    .withProperty("nivas.services.identity", "http://localhost:8081");
            assertThat(LeadProductionGuard.check(env)).as(nivasEnv).isEmpty();
        }
        assertThat(LeadProductionGuard.check(new MockEnvironment()
                .withProperty("nivas.services.identity", "http://localhost:8081"))).isEmpty();
    }

    @Test
    void loopbackInEveryUsualSpellingCountsAsThisMachine() {
        for (String url : new String[] { "http://localhost:8081", "http://LocalHost", "http://127.0.0.1:1",
                "http://127.1.2.3:8081", "http://[::1]:8081", "http://0.0.0.0:8081", "http://api.localhost:8081",
                "localhost:8081" }) {
            assertThat(LeadProductionGuard.isLocal(url)).as(url).isTrue();
        }
        for (String url : new String[] { "http://identity-service:8081", "https://identity.nivas.in",
                "http://10.0.3.7:8081", "http://localhost-proxy.internal:8081", "", null }) {
            assertThat(LeadProductionGuard.isLocal(url)).as(String.valueOf(url)).isFalse();
        }
    }
}
