package com.nivas.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** BE1-08 for the gateway: refused in production, untouched elsewhere. */
class GatewayProductionGuardTest {

    @Test
    void refusesDevelopmentKeyAndLocalhostOriginsInProduction() {
        MockEnvironment env = new MockEnvironment().withProperty("NIVAS_ENV", "production")
                .withProperty("nivas.edge.trusted-key", "dev-only-edge-trusted-key-change-me-0123456789")
                .withProperty("nivas.edge.allowed-origins", "https://www.nivas.in,http://localhost:3000");
        assertThat(GatewayProductionGuard.check(env)).containsExactly(
                "NIVAS_EDGE_TRUSTED_KEY still has a development default", "NIVAS_ALLOWED_ORIGINS includes localhost")
                .noneMatch(message -> message.contains("dev-only-edge"));
    }

    @Test
    void realValuesPassInProduction() {
        MockEnvironment env = new MockEnvironment().withProperty("NIVAS_ENV", "production")
                .withProperty("nivas.edge.trusted-key", "k3y-from-the-secret-store-0123456789")
                .withProperty("nivas.edge.allowed-origins", "https://www.nivas.in");
        assertThat(GatewayProductionGuard.check(env)).isEmpty();
    }

    @Test
    void developmentIsUntouched() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("nivas.edge.trusted-key", "dev-only-edge-trusted-key-change-me-0123456789")
                .withProperty("nivas.edge.allowed-origins", "http://localhost:3000");
        assertThat(GatewayProductionGuard.check(env)).isEmpty();
    }

    @Test
    void refusesAShortKeyAndAnotherSpellingOfProduction() {
        MockEnvironment shortKey = new MockEnvironment().withProperty("NIVAS_ENV", "production")
                .withProperty("nivas.edge.trusted-key", "k3y-0123456789abcdef0123456789")
                .withProperty("nivas.edge.allowed-origins", "https://www.nivas.in");
        assertThat(GatewayProductionGuard.check(shortKey))
                .containsExactly("NIVAS_EDGE_TRUSTED_KEY must be at least 32 characters");

        MockEnvironment shouting = new MockEnvironment().withProperty("NIVAS_ENV", "Production")
                .withProperty("nivas.edge.trusted-key", "k3y-from-the-secret-store-0123456789")
                .withProperty("nivas.edge.allowed-origins", "https://www.nivas.in");
        assertThat(GatewayProductionGuard.check(shouting))
                .containsExactly("NIVAS_ENV must be exactly 'production' (lower case)");
    }
}
