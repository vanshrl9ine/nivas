package com.nivas.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * The production configuration guard for the gateway (BE1-08).
 *
 * <p>The services get theirs from nivas-commons ({@code ProductionConfigGuard});
 * the gateway deliberately does not depend on commons (it would bring the
 * services' security chain to the edge), so the rules that concern the
 * gateway's own settings live here. With {@code NIVAS_ENV=production} it
 * refuses a development value ({@code dev-only}, {@code change-me}) as the
 * trusted edge key or one shorter than 32 characters, {@code localhost} in
 * the allowed browser origins, and any spelling of {@code production} other
 * than the exact lower-case one the Spring profile matches.
 * {@code NIVAS_LB_CIDR_REGEX} is required by the production profile itself.
 * Messages name the variable, never the value.
 */
public class GatewayProductionGuard implements EnvironmentPostProcessor, Ordered {

    static final int MIN_KEY_LENGTH = 32;

    private static final Pattern LOCALHOST = Pattern.compile("(?i)(localhost|127\\.0\\.0\\.1|\\[::1])");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        List<String> refusals = check(environment);
        if (!refusals.isEmpty()) {
            throw new IllegalStateException("Gateway configuration refused for NIVAS_ENV=production:\n - "
                    + String.join("\n - ", refusals));
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    static List<String> check(ConfigurableEnvironment environment) {
        List<String> refusals = new ArrayList<>();
        String nivasEnv = environment.getProperty("NIVAS_ENV", "").trim();
        if (!"production".equals(nivasEnv.toLowerCase(Locale.ROOT))) {
            return refusals;
        }
        if (!"production".equals(nivasEnv)) {
            // Spring activates the production profile (load-balancer trust, LB CIDR)
            // only for the exact lower-case value; any other spelling would run
            // production without it.
            refusals.add("NIVAS_ENV must be exactly 'production' (lower case)");
        }
        String key = safeGet(environment, "nivas.edge.trusted-key");
        // A blank key turns the trusted lane off, which is allowed.
        if (key != null && !key.isBlank()) {
            String k = key.toLowerCase(Locale.ROOT);
            if (k.contains("dev-only") || k.contains("change-me")) {
                refusals.add("NIVAS_EDGE_TRUSTED_KEY still has a development default");
            } else if (key.trim().length() < MIN_KEY_LENGTH) {
                refusals.add("NIVAS_EDGE_TRUSTED_KEY must be at least " + MIN_KEY_LENGTH + " characters");
            }
        }
        String origins = safeGet(environment, "nivas.edge.allowed-origins");
        if (origins != null && LOCALHOST.matcher(origins).find()) {
            refusals.add("NIVAS_ALLOWED_ORIGINS includes localhost");
        }
        return refusals;
    }

    private static String safeGet(ConfigurableEnvironment environment, String name) {
        try {
            return environment.getProperty(name);
        } catch (RuntimeException unresolvable) {
            return null;
        }
    }
}
