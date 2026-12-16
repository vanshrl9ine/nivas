package com.nivas.platform;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** §A5.0: readiness says whether payments are on, and nothing else about the gateway. */
class NivasAdapterHealthAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NivasAdapterHealthAutoConfiguration.class));

    @Test
    void paymentsFollowThePaidPlansSwitch() {
        runner.withPropertyValues("nivas.payments.gateway=razorpay", "nivas.payments.paid-plans-enabled=true",
                "nivas.payments.razorpay.key-id=rzp_live_secretish").run(context -> {
                    Health health = context.getBean("paymentsHealthIndicator", HealthIndicator.class).health();
                    assertThat(health.getStatus()).isEqualTo(Status.UP);
                    assertThat(health.getDetails()).containsExactly(java.util.Map.entry("payments", "enabled"));
                    assertThat(health.toString()).doesNotContain("rzp_live").doesNotContain("razorpay");
                });
        runner.withPropertyValues("nivas.payments.gateway=mock").run(context -> assertThat(
                context.getBean("paymentsHealthIndicator", HealthIndicator.class).health().getDetails())
                .containsEntry("payments", "disabled"));
    }

    @Test
    void absentWithoutAGateway() {
        runner.run(context -> assertThat(context).doesNotHaveBean("paymentsHealthIndicator"));
    }
}
