package com.nivas.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

/**
 * BE1-08: one case per rule, refused in production and passing outside it,
 * plus the real start-up path (registered through spring.factories).
 */
class ProductionConfigGuardTest {

    private static final String REAL_SECRET = "a-real-looking-secret-0123456789abcdef";

    /** A clean production configuration: every rule passes. */
    private static Map<String, Object> production() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("NIVAS_ENV", "production");
        p.put("spring.application.name", "listing-service");
        return p;
    }

    /** Raw application.yml values (placeholders unresolved), like Boot's config-data source. */
    private static MockEnvironment env(Map<String, Object> props, Map<String, Object> applicationYml) {
        MockEnvironment env = new MockEnvironment();
        props.forEach((k, v) -> env.setProperty(k, String.valueOf(v)));
        env.getPropertySources().addLast(new MapPropertySource("Config resource 'application.yml'", applicationYml));
        return env;
    }

    private static MockEnvironment env(Map<String, Object> props) {
        return env(props, Map.of());
    }

    private static ProductionConfigGuard.Result check(MockEnvironment env) {
        return ProductionConfigGuard.check(env);
    }

    private static MockEnvironment monetization(Map<String, Object> extra) {
        Map<String, Object> p = production();
        p.put("spring.application.name", "monetization-service");
        p.put("NIVAS_PAYMENT_GATEWAY", "razorpay");
        p.put("NIVAS_WEBHOOK_SECRET", REAL_SECRET);
        p.put("NIVAS_CLIENT_SECRET", REAL_SECRET);
        p.put("NIVAS_RAZORPAY_KEY_ID", "rzp_live_abc123");
        p.put("NIVAS_RAZORPAY_KEY_SECRET", REAL_SECRET);
        p.put("NIVAS_RAZORPAY_WEBHOOK_SECRET", REAL_SECRET);
        p.putAll(extra);
        Map<String, Object> yml = new LinkedHashMap<>();
        yml.put("nivas.payments.gateway", "${NIVAS_PAYMENT_GATEWAY:mock}");
        yml.put("nivas.payments.webhook-secret", "${NIVAS_WEBHOOK_SECRET:dev-only-webhook-secret-change-me}");
        yml.put("nivas.payments.paid-plans-enabled", "${NIVAS_PAID_PLANS_ENABLED:false}");
        yml.put("nivas.client.secret", "${NIVAS_CLIENT_SECRET:dev-monetization-secret}");
        return env(p, yml);
    }

    @Test
    @DisplayName("a clean production configuration passes")
    void cleanProduction() {
        assertThat(check(env(production())).refusals()).isEmpty();
        assertThat(check(monetization(Map.of())).refusals()).isEmpty();
    }

    @Test
    @DisplayName("default webhook secret: refused, naming NIVAS_WEBHOOK_SECRET and never the value")
    void defaultWebhookSecret() {
        Map<String, Object> p = new LinkedHashMap<>(production());
        p.put("spring.application.name", "monetization-service");
        p.put("NIVAS_PAYMENT_GATEWAY", "razorpay");
        p.put("NIVAS_CLIENT_SECRET", REAL_SECRET);
        p.put("NIVAS_RAZORPAY_KEY_ID", "rzp_live_abc123");
        p.put("NIVAS_RAZORPAY_KEY_SECRET", REAL_SECRET);
        p.put("NIVAS_RAZORPAY_WEBHOOK_SECRET", REAL_SECRET);
        MockEnvironment env = env(p, Map.of(
                "nivas.payments.gateway", "${NIVAS_PAYMENT_GATEWAY:mock}",
                "nivas.payments.webhook-secret", "${NIVAS_WEBHOOK_SECRET:dev-only-webhook-secret-change-me}",
                "nivas.client.secret", "${NIVAS_CLIENT_SECRET:dev-monetization-secret}"));
        assertThat(check(env).refusals())
                .containsExactly("NIVAS_WEBHOOK_SECRET still has a development default")
                .noneMatch(r -> r.contains("dev-only-webhook"));
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "NIVAS_OTP_PEPPER, dev-only-otp-pepper-change-me-0123456789",
            "some.property, please-change-me",
            "NIVAS_CLIENT_SEARCH, {noop}dev-search-secret",
            "nivas.client.secret, dev-search-secret" })
    @DisplayName("development values anywhere: refused in production, accepted outside it")
    void developmentValues(String name, String value) {
        Map<String, Object> p = production();
        p.put(name, value);
        assertThat(check(env(p)).refusals()).containsExactly(name + " still has a development default");

        p.put("NIVAS_ENV", "local");
        assertThat(check(env(p)).refusals()).isEmpty();
    }

    @Test
    @DisplayName("a dev client secret from a placeholder default names the variable")
    void clientSecretDefault() {
        MockEnvironment env = env(production(),
                Map.of("nivas.client.secret", "${NIVAS_CLIENT_SECRET:dev-search-secret}"));
        assertThat(check(env).refusals()).containsExactly("NIVAS_CLIENT_SECRET still has a development default");
    }

    @Test
    @DisplayName("DEC-115 d: a service URL left on its localhost default is refused, naming the variable")
    void localhostServiceUrls() {
        Map<String, Object> yml = Map.of(
                "nivas.services.identity", "${NIVAS_IDENTITY_URL:http://localhost:8081}",
                "nivas.services.search", "${NIVAS_SEARCH_URL:http://localhost:8083}",
                "nivas.client.token-uri", "${NIVAS_TOKEN_URI:http://localhost:8081/oauth2/token}");
        assertThat(check(env(production(), yml)).refusals()).containsExactlyInAnyOrder(
                "NIVAS_IDENTITY_URL points at localhost (nivas.services.identity)",
                "NIVAS_SEARCH_URL points at localhost (nivas.services.search)",
                "NIVAS_TOKEN_URI points at localhost (nivas.client.token-uri)");

        Map<String, Object> p = production();
        p.put("NIVAS_IDENTITY_URL", "http://identity-service:8081");
        p.put("NIVAS_SEARCH_URL", "http://127.0.0.1:8083");
        p.put("NIVAS_TOKEN_URI", "http://identity-service:8081/oauth2/token");
        assertThat(check(env(p, yml)).refusals())
                .containsExactly("NIVAS_SEARCH_URL points at localhost (nivas.services.search)");
        p.put("NIVAS_SEARCH_URL", "http://search-service:8083");
        assertThat(check(env(p, yml)).refusals()).isEmpty();

        // Outside production the defaults are the point.
        Map<String, Object> local = new LinkedHashMap<>(Map.of("NIVAS_ENV", "local"));
        assertThat(check(env(local, yml)).refusals()).isEmpty();
    }

    @Test
    @DisplayName("identity: empty signing key refused")
    void emptySigningKey() {
        MockEnvironment env = env(production(), Map.of("nivas.identity.signing-key", "${NIVAS_SIGNING_KEY:}"));
        assertThat(check(env).refusals()).singleElement().asString().contains("nivas.identity.signing-key");

        Map<String, Object> p = production();
        p.put("NIVAS_SIGNING_KEY", "-----BEGIN PRIVATE KEY-----x");
        assertThat(check(env(p, Map.of("nivas.identity.signing-key", "${NIVAS_SIGNING_KEY:}"))).refusals())
                .isEmpty();
    }

    @Test
    @DisplayName("OTP codes in logs refused")
    void logOtpCodes() {
        MockEnvironment env = env(production(),
                Map.of("nivas.notifications.log-otp-codes", "${NIVAS_LOG_OTP_CODES:false}"));
        assertThat(check(env).refusals()).isEmpty();
        Map<String, Object> p = production();
        p.put("NIVAS_LOG_OTP_CODES", "true");
        assertThat(check(env(p, Map.of("nivas.notifications.log-otp-codes", "${NIVAS_LOG_OTP_CODES:false}")))
                .refusals()).anyMatch(r -> r.contains("log-otp-codes")).anyMatch(r -> r.contains("NIVAS_LOG_OTP_CODES"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = { "NIVAS_ALLOWED_ORIGINS|https://www.nivas.in,http://localhost:3000",
            "nivas.security.allowed-origins|http://127.0.0.1:3000" })
    @DisplayName("localhost in allowed origins refused")
    void localhostOrigins(String name, String value) {
        Map<String, Object> p = production();
        p.put(name, value);
        assertThat(check(env(p)).refusals()).containsExactly(name + " includes localhost");
        p.put(name, "https://www.nivas.in");
        assertThat(check(env(p)).refusals()).isEmpty();
    }

    @Test
    @DisplayName("UAT-182: mock or unset gateway refused in production")
    void mockGateway() {
        assertThat(check(monetization(Map.of("NIVAS_PAYMENT_GATEWAY", "mock"))).refusals())
                .singleElement().asString().startsWith("nivas.payments.gateway (NIVAS_PAYMENT_GATEWAY) is mock");
        Map<String, Object> p = production();
        p.put("spring.application.name", "monetization-service");
        assertThat(check(env(p)).refusals()).anyMatch(r -> r.startsWith("nivas.payments.gateway"));
    }

    @Test
    @DisplayName("Razorpay test key refused")
    void razorpayTestKey() {
        assertThat(check(monetization(Map.of("NIVAS_RAZORPAY_KEY_ID", "rzp_test_abc123"))).refusals())
                .containsExactly("NIVAS_RAZORPAY_KEY_ID is a Razorpay test key (rzp_test_)");
        assertThat(check(monetization(Map.of("NIVAS_RAZORPAY_KEY_ID", "rzp_live_abc123"))).refusals()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "staging, true", "production, true", "uat, true", "local, false", "test, false", "ci, false",
            "'', true" })
    @DisplayName("paid plans with the mock: refused everywhere except local, test and ci")
    void paidPlansWithMock(String nivasEnv, boolean refused) {
        MockEnvironment env = env(Map.of("NIVAS_ENV", nivasEnv, "NIVAS_PAID_PLANS_ENABLED", "true"),
                Map.of("nivas.payments.gateway", "${NIVAS_PAYMENT_GATEWAY:mock}",
                        "nivas.payments.paid-plans-enabled", "${NIVAS_PAID_PLANS_ENABLED:false}"));
        assertThat(check(env).refusals().stream().anyMatch(r -> r.startsWith("NIVAS_PAID_PLANS_ENABLED=true")))
                .isEqualTo(refused);
    }

    @Test
    @DisplayName("paid plans with a real gateway in production need every GST variable")
    void gstVariables() {
        assertThat(check(monetization(Map.of("NIVAS_PAID_PLANS_ENABLED", "true"))).refusals())
                .containsExactly("NIVAS_GSTIN is empty while paid plans are on: invoices need it",
                        "NIVAS_GST_STATE_CODE is empty while paid plans are on: invoices need it",
                        "NIVAS_LEGAL_NAME is empty while paid plans are on: invoices need it",
                        "NIVAS_REGISTERED_ADDRESS is empty while paid plans are on: invoices need it");
        assertThat(check(monetization(Map.of("NIVAS_PAID_PLANS_ENABLED", "true", "NIVAS_GSTIN", "29ABCDE1234F1ZW",
                "NIVAS_GST_STATE_CODE", "29", "NIVAS_LEGAL_NAME", "Nivas Technologies Private Limited",
                "NIVAS_REGISTERED_ADDRESS", "Bengaluru"))).refusals()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "false, 587, true", "false, 25, true", "false, 465, false", "true, 587, false" })
    @DisplayName("SMTP without STARTTLS is refused except on 465")
    void smtpStartTls(String startTls, String port, boolean refused) {
        Map<String, Object> p = production();
        p.put("NIVAS_EMAIL_PROVIDER", "smtp");
        p.put("NIVAS_SMTP_STARTTLS", startTls);
        p.put("NIVAS_SMTP_PORT", port);
        assertThat(check(env(p)).refusals().isEmpty()).isEqualTo(!refused);
    }

    @Test
    @DisplayName("uploads need an https media base URL")
    void mediaBaseUrl() {
        Map<String, Object> p = production();
        p.put("NIVAS_MEDIA_UPLOADS_ENABLED", "true");
        assertThat(check(env(p)).refusals()).singleElement().asString().startsWith("NIVAS_MEDIA_BASE_URL");
        p.put("NIVAS_MEDIA_BASE_URL", "http://media.nivas.in");
        assertThat(check(env(p)).refusals()).hasSize(1);
        p.put("NIVAS_MEDIA_BASE_URL", "https://media.nivas.in");
        assertThat(check(env(p)).refusals()).isEmpty();
    }

    @Test
    @DisplayName("notification-service needs NIVAS_POSTAL_ADDRESS; logging SMS is a warning, not a refusal")
    void notificationService() {
        Map<String, Object> p = production();
        p.put("spring.application.name", "notification-service");
        ProductionConfigGuard.Result result = check(env(p));
        assertThat(result.refusals()).containsExactly(
                "NIVAS_POSTAL_ADDRESS is empty: every email must carry the postal address");
        assertThat(result.warnings()).contains("NIVAS_SMS_PROVIDER is logging: phone OTP answers 503 sms_unavailable");

        p.put("NIVAS_POSTAL_ADDRESS", "Nivas, 1 MG Road, Bengaluru 560001");
        p.put("NIVAS_SMS_PROVIDER", "exotel");
        result = check(env(p));
        assertThat(result.refusals()).isEmpty();
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    @DisplayName("B1-W2-8: SMTP mail needs public https site and API URLs")
    void smtpMailNeedsPublicUrls() {
        Map<String, Object> p = production();
        p.put("spring.application.name", "notification-service");
        p.put("NIVAS_POSTAL_ADDRESS", "Nivas, 1 MG Road, Bengaluru 560001");
        p.put("NIVAS_EMAIL_PROVIDER", "smtp");
        assertThat(check(env(p)).refusals()).containsExactlyInAnyOrder(
                "NIVAS_SITE_URL is empty: email links and one-click unsubscribe need it",
                "NIVAS_PUBLIC_API_URL is empty: email links and one-click unsubscribe need it");
        p.put("NIVAS_SITE_URL", "http://localhost:3000");
        p.put("NIVAS_PUBLIC_API_URL", "https://api.localhost");
        assertThat(check(env(p)).refusals()).containsExactlyInAnyOrder(
                "NIVAS_SITE_URL must be a public https URL, not http://localhost:3000",
                "NIVAS_PUBLIC_API_URL must be a public https URL, not https://api.localhost");
        p.put("NIVAS_SITE_URL", "https://www.nivas.in");
        p.put("NIVAS_PUBLIC_API_URL", "https://api.nivas.in");
        assertThat(check(env(p)).refusals()).isEmpty();
        // Without real mail the URLs are not needed.
        p.remove("NIVAS_SITE_URL");
        p.put("NIVAS_EMAIL_PROVIDER", "logging");
        assertThat(check(env(p)).refusals()).isEmpty();
    }

    @Test
    @DisplayName("warnings: DEBUG logging, tracing above 0.2, waived admin email check")
    void warnings() {
        Map<String, Object> p = production();
        p.put("logging.level.com.nivas", "DEBUG");
        p.put("management.tracing.sampling.probability", "1.0");
        p.put("NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL", "false");
        ProductionConfigGuard.Result result = check(env(p));
        assertThat(result.refusals()).isEmpty();
        assertThat(result.warnings()).containsExactlyInAnyOrder("logging.level.com.nivas is DEBUG in production",
                "management.tracing.sampling.probability is above 0.2",
                "NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL=false is ignored in production");
        p.put("management.tracing.sampling.probability", "0.1");
        p.remove("logging.level.com.nivas");
        p.remove("NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL");
        assertThat(check(env(p)).warnings()).isEmpty();
    }

    @Test
    @DisplayName("outside production only the paid-plans rule applies")
    void developmentIsUntouched() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("NIVAS_ENV", "local");
        p.put("NIVAS_OTP_PEPPER", "dev-only-otp-pepper-change-me-0123456789");
        p.put("NIVAS_ALLOWED_ORIGINS", "http://localhost:3000");
        p.put("NIVAS_LOG_OTP_CODES", "true");
        p.put("spring.application.name", "notification-service");
        assertThat(check(env(p)).refusals()).isEmpty();
        assertThat(check(env(p)).warnings()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "staging", "uat", "''" })
    @DisplayName("B1-W1-10: outside local, ci and test (unset included) a secret keeps no development default")
    void developmentSecretsOnlyInDevelopment(String nivasEnv) {
        Map<String, Object> p = new LinkedHashMap<>();
        if (!nivasEnv.isEmpty()) {
            p.put("NIVAS_ENV", nivasEnv);
        }
        p.put("NIVAS_OTP_PEPPER", "dev-only-otp-pepper-change-me-0123456789");
        p.put("NIVAS_ALLOWED_ORIGINS", "http://localhost:3000");
        MockEnvironment env = env(p, Map.of("nivas.client.secret", "${NIVAS_CLIENT_SECRET:dev-search-secret}",
                "nivas.media.s3.endpoint", "${NIVAS_MEDIA_S3_ENDPOINT:http://localhost:9000}"));
        String described = nivasEnv.isEmpty() ? "unset" : nivasEnv;
        assertThat(check(env).refusals()).containsExactlyInAnyOrder(
                "NIVAS_CLIENT_SECRET still has a development default; development secrets are only allowed when "
                        + "NIVAS_ENV is local, ci or test (NIVAS_ENV is " + described + ")",
                "NIVAS_OTP_PEPPER still has a development default; development secrets are only allowed when "
                        + "NIVAS_ENV is local, ci or test (NIVAS_ENV is " + described + ")")
                .noneMatch(message -> message.contains("dev-only-otp") || message.contains("dev-search"));
        // Real secrets pass, and the production-only rules (localhost origins) do not apply here.
        p.put("NIVAS_OTP_PEPPER", REAL_SECRET);
        p.put("NIVAS_CLIENT_SECRET", REAL_SECRET);
        assertThat(check(env(p, Map.of("nivas.client.secret", "${NIVAS_CLIENT_SECRET:dev-search-secret}")))
                .refusals()).isEmpty();
    }

    @Test
    @DisplayName("production with Razorpay: an empty key id, key secret or webhook secret is refused")
    void razorpayKeysRequired() {
        assertThat(check(monetization(Map.of("NIVAS_RAZORPAY_KEY_ID", "", "NIVAS_RAZORPAY_KEY_SECRET", " ",
                "NIVAS_RAZORPAY_WEBHOOK_SECRET", ""))).refusals()).containsExactlyInAnyOrder(
                        "NIVAS_RAZORPAY_KEY_ID is empty: the Razorpay gateway cannot take or verify payments",
                        "NIVAS_RAZORPAY_KEY_SECRET is empty: the Razorpay gateway cannot take or verify payments",
                        "NIVAS_RAZORPAY_WEBHOOK_SECRET is empty: the Razorpay gateway cannot take or verify payments");
    }

    @Test
    @DisplayName("the guard runs at start-up through spring.factories and stops the application")
    void refusesStartup() {
        SpringApplication app = new SpringApplication(Empty.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        assertThatThrownBy(() -> app.run("--NIVAS_ENV=production",
                "--nivas.payments.webhook-secret=dev-only-webhook-secret-change-me", "--spring.main.banner-mode=off"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nivas.payments.webhook-secret still has a development default")
                .hasMessageNotContaining("dev-only-webhook-secret-change-me");

        app.run("--NIVAS_ENV=local", "--nivas.payments.webhook-secret=dev-only-webhook-secret-change-me",
                "--spring.main.banner-mode=off").close();
    }

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }
}
