package com.nivas.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Period;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class LeadPropertiesTest {

    private final ApplicationContextRunner service = new ApplicationContextRunner().withUserConfiguration(Bound.class);

    @Test
    void leadsAreKeptFor24MonthsUnlessConfigured() {
        service.run(context -> assertThat(context.getBean(LeadProperties.class).retention())
                .isEqualTo(Period.ofMonths(24)));
        service.withPropertyValues("nivas.lead.retention=P1Y").run(context -> assertThat(
                context.getBean(LeadProperties.class).retention()).isEqualTo(Period.ofYears(1)));
    }

    /** Either would delete every enquiry on the next run. */
    @ParameterizedTest
    @ValueSource(strings = { "P0M", "P-24M", "P1M-40D" })
    void aRetentionThatIsNotPositiveStopsTheStart(String retention) {
        service.withPropertyValues("nivas.lead.retention=" + retention).run(context -> assertThat(context)
                .getFailure().rootCause().hasMessageContaining("nivas.lead.retention must be positive"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(LeadProperties.class)
    static class Bound {
    }
}
