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
 * trusted edge key, and {@code localhost} in the allowed browser origins.
 * {@code NIVAS_LB_CIDR_REGEX} is required by the production profile itself.
 * Messages name the variable, never the value.
 */
public class GatewayProductionGuard implements EnvironmentPostProcessor, Ordered {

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
        String nivasEnv = environment.getProperty("NIVAS_ENV", "");
        if (!"production".equals(nivasEnv.trim().toLowerCase(Locale.ROOT))) {
            return refusals;
        }
        String key = safeGet(environment, "nivas.edge.trusted-key");
        if (key != null) {
            String k = key.toLowerCase(Locale.ROOT);
            if (k.contains("dev-only") || k.contains("change-me")) {
                refusals.add("NIVAS_EDGE_TRUSTED_KEY still has a development default");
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
