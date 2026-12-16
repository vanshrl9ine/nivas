package com.nivas.testsupport;

import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Every application a test starts runs with {@code NIVAS_ENV=test} unless the
 * test (or the machine, as CI sets {@code ci}) says otherwise.
 *
 * <p>Development secrets are only used when {@code NIVAS_ENV} is local, ci or
 * test (B1-W1-10); an unset value is treated as a real environment and refuses
 * to start with the built-in secrets. Added as the lowest-precedence source,
 * after the configuration files are read (so it activates no profile), and
 * before the production guard runs.
 */
public class TestEnvironmentDefaults implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE = "nivasTestDefaults";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.getProperty("NIVAS_ENV") == null && !environment.getPropertySources().contains(SOURCE)) {
            environment.getPropertySources().addLast(new MapPropertySource(SOURCE, Map.of("NIVAS_ENV", "test")));
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10;
    }
}
