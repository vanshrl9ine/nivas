package com.nivas.platform;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

import com.nivas.common.NivasEnvironment;

/**
 * Refuses to start a service whose configuration is not fit for production
 * (backlog BE1-08, §3.18; tech-design §6.1 B1-10 and §A5.0).
 *
 * <p>Runs in every service that depends on nivas-commons, after the
 * application's own configuration files are loaded. With
 * {@code NIVAS_ENV=production} it refuses:
 * <ul>
 *   <li>any effective value that is a development value: it contains
 *       {@code dev-only}, {@code change-me} or {@code {noop}dev-}, or a
 *       property whose name ends in {@code secret} starts with {@code dev-}
 *       (the services' client secrets). A value that came from a placeholder
 *       default ({@code ${NIVAS_WEBHOOK_SECRET:dev-only-…}}) is reported by
 *       the variable's name, so the message says what to set;</li>
 *   <li>an empty {@code nivas.identity.signing-key} (identity would sign with a
 *       key generated at start-up: sessions break on every restart and across
 *       instances);</li>
 *   <li>OTP codes printed to logs ({@code …log-otp-codes=true});</li>
 *   <li>{@code localhost} or {@code 127.0.0.1} in the allowed browser origins;</li>
 *   <li>a service URL ({@code nivas.services.*}, {@code nivas.client.token-uri})
 *       on {@code localhost} or {@code 127.0.0.1}: the default when its
 *       {@code NIVAS_*_URL} is unset, so a missing URL would quietly turn a
 *       check off (DEC-115 d);</li>
 *   <li>the mock or an unset payment gateway, and a Razorpay test key id
 *       ({@code rzp_test_…});</li>
 *   <li>SMTP with STARTTLS off on a port other than 465;</li>
 *   <li>photo uploads with a non-https {@code NIVAS_MEDIA_BASE_URL};</li>
 *   <li>notification-service without {@code NIVAS_POSTAL_ADDRESS} (every
 *       email must carry it);</li>
 *   <li>monetization-service with paid plans on and any GST variable empty.</li>
 * </ul>
 * In <b>any</b> environment other than local, test and CI (an unset
 * {@code NIVAS_ENV} included) it refuses paid plans with the mock gateway, and
 * a secret-named property ({@code secret}, {@code password}, {@code pepper})
 * that still has its development value (B1-W1-10). In production it also
 * refuses the Razorpay gateway with an empty key id, key secret or webhook
 * secret. In production it warns (does not refuse) for
 * DEBUG or TRACE logging, trace sampling above 0.2, SMS on the logging
 * provider and a waived admin email check.
 *
 * <p>Token secrets are not checked here: an unset one has no property to scan.
 * {@code SignedTokens.fromEnvironment} enforces them itself (no development
 * fallback in production) and {@code nivas.tokens.required-purposes} makes a
 * missing one refuse start-up.
 *
 * <p>Messages name the property or variable, never the value.
 */
public class ProductionConfigGuard implements EnvironmentPostProcessor, Ordered {

    /** Environments where paid plans may run on the mock gateway (the development ones; not unset). */
    static final Set<String> MOCK_PAYMENTS_ALLOWED = NivasEnvironment.DEVELOPMENT;

    /** Property or variable names that hold a secret, for the rule outside the development environments. */
    private static final Pattern SECRET_NAME = Pattern.compile("(?i).*(secret|password|pepper).*");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)(?::[^}]*)?}");
    private static final Pattern LOCALHOST = Pattern.compile("(?i)(localhost|127\\.0\\.0\\.1|\\[::1])");
    private static final double MAX_TRACE_SAMPLING = 0.2;

    private final Log log;

    public ProductionConfigGuard(DeferredLogFactory logFactory) {
        this.log = logFactory.getLog(ProductionConfigGuard.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Result result = check(environment);
        result.warnings().forEach(log::warn);
        if (!result.refusals().isEmpty()) {
            throw new IllegalStateException("Configuration refused for NIVAS_ENV=" + nivasEnv(environment)
                    + ":\n - " + String.join("\n - ", result.refusals()));
        }
    }

    /** Runs after the application's configuration files have been loaded. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /** What the guard would refuse and warn about, without throwing. */
    public record Result(List<String> refusals, List<String> warnings) {
    }

    public static Result check(ConfigurableEnvironment env) {
        Set<String> refusals = new TreeSet<>();
        List<String> warnings = new ArrayList<>();
        String nivasEnv = nivasEnv(env);
        boolean production = NivasEnvironment.isProduction(nivasEnv);

        // Any environment except local, test and CI: no paid plans on the mock.
        if (!MOCK_PAYMENTS_ALLOWED.contains(nivasEnv) && isTrue(first(env, "nivas.payments.paid-plans-enabled",
                "NIVAS_PAID_PLANS_ENABLED")) && isMockGateway(env)) {
            refusals.add("NIVAS_PAID_PLANS_ENABLED=true with the mock payment gateway (NIVAS_PAYMENT_GATEWAY) "
                    + "is only allowed when NIVAS_ENV is local, test or ci");
        }

        Map<String, String> raw = rawValues(env);

        if (!production) {
            // B1-W1-10: outside local, ci and test (staging, or NIVAS_ENV unset) a
            // secret may not keep its public development default either.
            if (!NivasEnvironment.isDevelopment(nivasEnv)) {
                raw.forEach((name, rawValue) -> {
                    String reported = reportedName(name, rawValue);
                    if ((SECRET_NAME.matcher(name).matches() || SECRET_NAME.matcher(reported).matches())
                            && isDevelopmentValue(name, safeGet(env, name))) {
                        refusals.add(reported + " still has a development default; development secrets are only "
                                + "allowed when NIVAS_ENV is local, ci or test (NIVAS_ENV is "
                                + NivasEnvironment.describe(nivasEnv) + ")");
                    }
                });
            }
            return new Result(List.copyOf(refusals), List.of());
        }

        raw.forEach((name, rawValue) -> {
            String value = safeGet(env, name);
            if (isDevelopmentValue(name, value)) {
                refusals.add(reportedName(name, rawValue) + " still has a development default");
            }
            if (name.toLowerCase(Locale.ROOT).replace('_', '-').endsWith("log-otp-codes") && isTrue(value)) {
                refusals.add(name + " is true: OTP codes would be written to logs");
            }
            if (name.startsWith("logging.level.") && value != null
                    && (value.equalsIgnoreCase("DEBUG") || value.equalsIgnoreCase("TRACE"))) {
                warnings.add(name + " is " + value.toUpperCase(Locale.ROOT) + " in production");
            }
        });

        if (env.containsProperty("nivas.identity.signing-key") && isBlank(env.getProperty("nivas.identity.signing-key"))) {
            refusals.add("nivas.identity.signing-key (NIVAS_SIGNING_KEY) is empty: tokens would be signed with a key "
                    + "generated at start-up");
        }

        for (String origins : new String[] { "nivas.security.allowed-origins", "nivas.edge.allowed-origins",
                "NIVAS_ALLOWED_ORIGINS" }) {
            String value = safeGet(env, origins);
            if (value != null && LOCALHOST.matcher(value).find()) {
                refusals.add(origins + " includes localhost");
            }
        }

        // DEC-115 (d): an unset NIVAS_<SERVICE>_URL falls back to localhost, and the callers then degrade quietly
        // (identity's phone check reads "not verified", the price check is skipped).
        raw.forEach((name, rawValue) -> {
            if (name.startsWith("nivas.services.") || name.equals("nivas.client.token-uri")) {
                String value = safeGet(env, name);
                if (value != null && LOCALHOST.matcher(value).find()) {
                    refusals.add(reportedName(name, rawValue) + " points at localhost (" + name + ")");
                }
            }
        });

        String application = env.getProperty("spring.application.name", "");
        boolean monetization = application.equals("monetization-service")
                || env.containsProperty("nivas.payments.gateway");
        if (monetization && isMockGateway(env)) {
            refusals.add("nivas.payments.gateway (NIVAS_PAYMENT_GATEWAY) is mock or unset: anyone could mark an "
                    + "order paid");
        }
        if (monetization && "razorpay".equalsIgnoreCase(trim(first(env, "nivas.payments.gateway",
                "NIVAS_PAYMENT_GATEWAY")))) {
            String[][] keys = { { "nivas.payments.razorpay.key-id", "NIVAS_RAZORPAY_KEY_ID" },
                    { "nivas.payments.razorpay.key-secret", "NIVAS_RAZORPAY_KEY_SECRET" },
                    { "nivas.payments.razorpay.webhook-secret", "NIVAS_RAZORPAY_WEBHOOK_SECRET" } };
            for (String[] key : keys) {
                if (isBlank(first(env, key[0], key[1]))) {
                    refusals.add(key[1] + " is empty: the Razorpay gateway cannot take or verify payments");
                }
            }
        }
        String keyId = first(env, "nivas.payments.razorpay.key-id", "NIVAS_RAZORPAY_KEY_ID");
        if (keyId != null && keyId.trim().startsWith("rzp_test_")) {
            refusals.add("NIVAS_RAZORPAY_KEY_ID is a Razorpay test key (rzp_test_)");
        }
        if (monetization && isTrue(first(env, "nivas.payments.paid-plans-enabled", "NIVAS_PAID_PLANS_ENABLED"))) {
            for (String gst : new String[] { "NIVAS_GSTIN", "NIVAS_GST_STATE_CODE", "NIVAS_LEGAL_NAME",
                    "NIVAS_REGISTERED_ADDRESS" }) {
                if (isBlank(safeGet(env, gst))) {
                    refusals.add(gst + " is empty while paid plans are on: invoices need it");
                }
            }
        }

        if ("smtp".equalsIgnoreCase(trim(safeGet(env, "NIVAS_EMAIL_PROVIDER")))
                && "false".equalsIgnoreCase(trim(safeGet(env, "NIVAS_SMTP_STARTTLS")))
                && !"465".equals(trim(safeGet(env, "NIVAS_SMTP_PORT")))) {
            refusals.add("NIVAS_SMTP_STARTTLS is false on a port other than 465: mail would be sent unencrypted");
        }

        if (isTrue(safeGet(env, "NIVAS_MEDIA_UPLOADS_ENABLED"))) {
            String base = trim(safeGet(env, "NIVAS_MEDIA_BASE_URL"));
            if (base == null || !base.toLowerCase(Locale.ROOT).startsWith("https://")) {
                refusals.add("NIVAS_MEDIA_BASE_URL must be an https URL when NIVAS_MEDIA_UPLOADS_ENABLED is true");
            }
        }

        if (application.equals("notification-service") && isBlank(safeGet(env, "NIVAS_POSTAL_ADDRESS"))) {
            refusals.add("NIVAS_POSTAL_ADDRESS is empty: every email must carry the postal address");
        }
        // B1-W2-8: real mail links to the site and offers one-click unsubscribe through the API.
        if (application.equals("notification-service")
                && "smtp".equalsIgnoreCase(trim(safeGet(env, "NIVAS_EMAIL_PROVIDER")))) {
            for (String url : new String[] { "NIVAS_SITE_URL", "NIVAS_PUBLIC_API_URL" }) {
                String value = trim(safeGet(env, url));
                if (value == null || value.isEmpty()) {
                    refusals.add(url + " is empty: email links and one-click unsubscribe need it");
                } else if (!value.toLowerCase(Locale.ROOT).startsWith("https://")
                        || LOCALHOST.matcher(value).find()) {
                    refusals.add(url + " must be a public https URL, not " + value);
                }
            }
        }

        String sampling = safeGet(env, "management.tracing.sampling.probability");
        if (sampling != null) {
            try {
                if (new BigDecimal(sampling.trim()).doubleValue() > MAX_TRACE_SAMPLING) {
                    warnings.add("management.tracing.sampling.probability is above " + MAX_TRACE_SAMPLING);
                }
            } catch (NumberFormatException ignored) {
                // Spring reports an unparseable value itself.
            }
        }
        if ((application.equals("notification-service") || application.equals("otp-service"))
                && (isBlank(safeGet(env, "NIVAS_SMS_PROVIDER"))
                        || "logging".equalsIgnoreCase(trim(safeGet(env, "NIVAS_SMS_PROVIDER"))))) {
            warnings.add("NIVAS_SMS_PROVIDER is logging: phone OTP answers 503 sms_unavailable");
        }
        if ("false".equalsIgnoreCase(trim(first(env, "nivas.identity.admin.require-verified-email",
                "NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL")))) {
            warnings.add("NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL=false is ignored in production");
        }
        return new Result(List.copyOf(refusals), List.copyOf(warnings));
    }

    /**
     * A development value: contains {@code dev-only}, {@code change-me} or
     * {@code {noop}dev-}, or is a secret-named property starting {@code dev-}.
     */
    static boolean isDevelopmentValue(String name, String value) {
        if (value == null) {
            return false;
        }
        String v = value.toLowerCase(Locale.ROOT);
        if (v.contains("dev-only") || v.contains("change-me") || v.contains("{noop}dev-")) {
            return true;
        }
        return name.toLowerCase(Locale.ROOT).endsWith("secret") && v.startsWith("dev-");
    }

    private static String reportedName(String name, String rawValue) {
        if (rawValue != null) {
            Matcher m = PLACEHOLDER.matcher(rawValue);
            if (m.find()) {
                return m.group(1);
            }
        }
        return name;
    }

    /** Every enumerable property, with the raw (unresolved) value from its highest-precedence source. */
    private static Map<String, String> rawValues(ConfigurableEnvironment env) {
        Map<String, String> raw = new LinkedHashMap<>();
        for (PropertySource<?> source : env.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable
                    && !"configurationProperties".equals(source.getName())) {
                for (String name : enumerable.getPropertyNames()) {
                    if (!raw.containsKey(name)) {
                        Object value = enumerable.getProperty(name);
                        raw.put(name, value == null ? null : value.toString());
                    }
                }
            }
        }
        return raw;
    }

    private static boolean isMockGateway(ConfigurableEnvironment env) {
        String gateway = trim(first(env, "nivas.payments.gateway", "NIVAS_PAYMENT_GATEWAY"));
        return gateway == null || gateway.isEmpty() || gateway.equalsIgnoreCase("mock");
    }

    private static String nivasEnv(ConfigurableEnvironment env) {
        String value = first(env, NivasEnvironment.VARIABLE, "nivas.env");
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String first(ConfigurableEnvironment env, String... names) {
        for (String name : names) {
            String value = safeGet(env, name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String safeGet(ConfigurableEnvironment env, String name) {
        try {
            return env.getProperty(name);
        } catch (RuntimeException unresolvable) {
            return null;
        }
    }

    private static boolean isTrue(String value) {
        return value != null && value.trim().equalsIgnoreCase("true");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }
}
