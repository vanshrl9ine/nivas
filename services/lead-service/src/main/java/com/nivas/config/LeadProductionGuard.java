package com.nivas.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import com.nivas.common.NivasEnvironment;

/**
 * Lead-service's own production rule, next to the shared
 * {@code ProductionConfigGuard} in nivas-commons (RC-BE-CORRECTNESS-2, DEC-115).
 *
 * <p>Lead calls listing, otp and identity at {@code nivas.services.*}, and each
 * URL defaults to {@code localhost} for a developer's machine. In production a
 * forgotten variable would send the call nowhere: the phone check would fail
 * closed on every reveal, and listing and OTP calls would fail the same way.
 * So with {@code NIVAS_ENV=production} a service URL whose host is
 * {@code localhost}, a loopback address or {@code 0.0.0.0} refuses start-up.
 * The message names the property, never its value.
 */
public class LeadProductionGuard implements EnvironmentPostProcessor, Ordered {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        List<String> refusals = check(environment);
        if (!refusals.isEmpty()) {
            throw new IllegalStateException("Lead configuration refused for NIVAS_ENV=production:\n - "
                    + String.join("\n - ", refusals));
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    static List<String> check(ConfigurableEnvironment environment) {
        List<String> refusals = new ArrayList<>();
        String nivasEnv = safeGet(environment, NivasEnvironment.VARIABLE);
        if (nivasEnv == null) {
            nivasEnv = safeGet(environment, "nivas.env");
        }
        if (!NivasEnvironment.isProduction(nivasEnv)) {
            return refusals;
        }
        Map<String, String> services;
        try {
            services = new TreeMap<>(Binder.get(environment)
                    .bind("nivas.services", Bindable.mapOf(String.class, String.class))
                    .orElse(Map.of()));
        } catch (RuntimeException unresolvable) {
            // An unresolvable placeholder fails start-up on its own, with Spring's message.
            return refusals;
        }
        services.forEach((name, url) -> {
            if (isLocal(url)) {
                refusals.add("nivas.services." + name + " (NIVAS_" + name.toUpperCase(Locale.ROOT).replace('-', '_')
                        + "_URL) points at this machine; set it to the service's address");
            }
        });
        return refusals;
    }

    /** Whether the URL's host is localhost, a loopback address or 0.0.0.0. */
    static boolean isLocal(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String host;
        try {
            host = URI.create(url.trim()).getHost();
        } catch (IllegalArgumentException unparseable) {
            host = null;
        }
        if (host == null) {
            // No parseable host: judge the text itself.
            String text = url.toLowerCase(Locale.ROOT);
            return text.contains("localhost") || text.contains("127.0.0.1") || text.contains("[::1]")
                    || text.contains("0.0.0.0");
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return host.equals("localhost") || host.endsWith(".localhost") || host.startsWith("127.")
                || host.equals("::1") || host.equals("0:0:0:0:0:0:0:1") || host.equals("0.0.0.0");
    }

    private static String safeGet(ConfigurableEnvironment environment, String name) {
        try {
            return environment.getProperty(name);
        } catch (RuntimeException unresolvable) {
            return null;
        }
    }
}
