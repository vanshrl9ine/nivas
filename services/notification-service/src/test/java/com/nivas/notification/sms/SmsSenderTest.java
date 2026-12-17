package com.nivas.notification.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.nivas.common.SignedTokens;
import com.nivas.notification.sms.SmsGateway.Kind;
import com.nivas.notification.sms.SmsGateway.SmsGatewayException;
import com.nivas.notification.sms.SmsGateway.SmsRequest;
import com.nivas.notification.sms.SmsGateway.SmsResult;
import com.nivas.notification.sms.SmsSender.Reason;
import com.nivas.notification.sms.SmsSender.SmsRefused;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@ExtendWith(OutputCaptureExtension.class)
class SmsSenderTest {

    private static final Map<String, String> CODE = Map.of("code", "482913", "expiresInMinutes", "10");

    private final SmsCaps caps = mock(SmsCaps.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final SignedTokens tokens = SignedTokens.withDevSecrets(Clock.systemUTC());

    @Test
    void theLoggingProviderCountsAsEnabledOnlyOnLocalCiAndTestStacks() {
        for (String env : new String[] { null, "", "local", "ci", "test", " CI " }) {
            assertThat(properties(env, "logging", null).enabled()).as(String.valueOf(env)).isTrue();
        }
        for (String env : new String[] { "staging", "production", "uat" }) {
            assertThat(properties(env, "logging", null).enabled()).as(env).isFalse();
            assertThat(properties(env, null, null).enabled()).as(env + " (provider unset)").isFalse();
        }
        // A real provider is enabled wherever it is configured.
        assertThat(properties("production", "exotel", null).enabled()).isTrue();
        // B3-W1-6: an unset NIVAS_ENV is told apart, so start-up can warn about it.
        assertThat(properties(null, "logging", null).environmentSet()).isFalse();
        assertThat(properties(" ", "logging", null).environmentSet()).isFalse();
        assertThat(properties("local", "logging", null).environmentSet()).isTrue();
    }

    @Test
    void dltTemplateIdsAreReadAsPairs() {
        SmsProperties props = properties(null, "exotel",
                " otp.sign_in = 1107000000000001 ,broken,=1107,lead.new=, otp.verify_phone=1107000000000002");
        assertThat(props.dltTemplateIdMap()).containsExactly(
                Map.entry("otp.sign_in", "1107000000000001"), Map.entry("otp.verify_phone", "1107000000000002"));
        assertThat(properties(null, "exotel", null).dltTemplateIdMap()).isEmpty();
    }

    @Test
    void propertiesNeverPrintTheirSecrets() {
        SmsProperties props = new SmsProperties("production", "exotel", "https://api.exotel.com", "sid-1",
                "key-secret", "token-secret", "NIVAS", "entity", null, 2000, 5, 10, null,
                Duration.ofSeconds(1), Duration.ofMillis(1500), Duration.ofSeconds(2), Duration.ofSeconds(5));
        assertThat(props.toString()).doesNotContain("key-secret").doesNotContain("token-secret")
                .doesNotContain("sid-1");
    }

    @Test
    void indianMobilesAreNormalisedAndEverythingElseRefused() {
        for (String raw : new String[] { "+919876543210", "9876543210", "09876543210", "+91-98765-43210",
                "98765 43210", "919876543210" }) {
            assertThat(SmsSender.normaliseIndianMobile(raw)).as(raw).isEqualTo("+919876543210");
        }
        for (String raw : new String[] { null, "", "+14155550100", "5876543210", "+9198765432", "abc" }) {
            assertThatThrownBy(() -> SmsSender.normaliseIndianMobile(raw)).as(String.valueOf(raw))
                    .isInstanceOfSatisfying(SmsRefused.class, r -> assertThat(r.reason()).isEqualTo(Reason.INVALID_NUMBER));
        }
    }

    @Test
    void sendsTheRegisteredTextWithItsDltIdsAndASignedCallback() {
        allowed();
        Recording gateway = new Recording(request -> new SmsResult("sid-1", "queued"));
        SmsSender sender = sender(gateway, properties(null, "exotel", "otp.sign_in=1107000000000001"));
        UUID delivery = UUID.randomUUID();

        SmsResult result = sender.send(delivery, "otp.login", "98765 43210", CODE, Kind.OTP);

        assertThat(result.providerMessageId()).isEqualTo("sid-1");
        SmsRequest sent = gateway.requests.getFirst();
        assertThat(sent.toE164()).isEqualTo("+919876543210");
        assertThat(sent.senderId()).isEqualTo("NIVAS");
        assertThat(sent.dltEntityId()).isEqualTo("1101000000000000");
        assertThat(sent.dltTemplateId()).isEqualTo("1107000000000001");
        assertThat(sent.text()).startsWith("482913 is your Nivas sign-in code. It expires in 10 minutes.");
        assertThat(sent.maskedText()).doesNotContain("482913");
        assertThat(sent.toString()).doesNotContain("482913").doesNotContain("9876543210");

        String prefix = "https://api.nivas.test" + SmsStatusController.PATH + "?t=";
        assertThat(sent.statusCallbackUrl()).startsWith(prefix);
        assertThat(tokens.verify(SignedTokens.SMS_CALLBACK, sent.statusCallbackUrl().substring(prefix.length())))
                .hasValueSatisfying(claims -> assertThat(claims).containsEntry("d", delivery.toString()));
        assertThat(meters.counter("nivas.sms.sent", "provider", "recording", "kind", "OTP").count()).isEqualTo(1);
    }

    @Test
    void aTemplateWithoutADltIdIsNotSentAndIsCounted(CapturedOutput output) {
        Recording gateway = new Recording(request -> new SmsResult("sid", "queued"));
        SmsSender sender = sender(gateway, properties(null, "exotel", "otp.sign_in=1107000000000001"));

        assertThatThrownBy(() -> sender.send(UUID.randomUUID(), "otp.lead_contact", "+919876543210", CODE, Kind.OTP))
                .isInstanceOfSatisfying(SmsRefused.class,
                        r -> assertThat(r.reason()).isEqualTo(Reason.UNREGISTERED_TEMPLATE));
        assertThatThrownBy(() -> sender.send(UUID.randomUUID(), "lead.follow-up", "+919876543210", Map.of(),
                Kind.TRANSACTIONAL)).isInstanceOf(SmsRefused.class);

        assertThat(gateway.requests).isEmpty();
        verify(caps, never()).take(anyString(), anyString());
        assertThat(meters.counter("sms_template_unregistered_total", "template", "otp.lead_contact").count())
                .isEqualTo(1);
        assertThat(output).contains("otp.lead_contact").doesNotContain("9876543210").doesNotContain("482913");
    }

    @Test
    void theLoggingProviderNeedsNoDltIdButIsRefusedWhereItCountsAsDisabled() {
        allowed();
        Recording gateway = new Recording(request -> new SmsResult(null, "LOGGED"));
        assertThat(sender(gateway, properties("local", "logging", null))
                .send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE, Kind.OTP).providerStatus())
                .isEqualTo("LOGGED");

        SmsSender staging = sender(gateway, properties("staging", "logging", null));
        assertThat(staging.enabled()).isFalse();
        assertThatThrownBy(() -> staging.send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE, Kind.OTP))
                .isInstanceOfSatisfying(SmsRefused.class, r -> assertThat(r.reason()).isEqualTo(Reason.DISABLED));
        assertThat(gateway.requests).hasSize(1);
    }

    @Test
    void aFailedSendIsRetriedOnceAndGivesItsCapSlotBack() {
        allowed();
        Recording gateway = new Recording(request -> {
            throw new SmsGatewayException("SMS provider answered HTTP 503", true, null);
        });
        SmsSender sender = sender(gateway, properties(null, "exotel", "otp.sign_in=1107000000000001"));

        assertThatThrownBy(() -> sender.send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE, Kind.OTP))
                .isInstanceOfSatisfying(SmsRefused.class,
                        r -> assertThat(r.reason()).isEqualTo(Reason.PROVIDER_FAILED));
        assertThat(gateway.requests).hasSize(2);
        verify(caps).release("+919876543210", "otp.sign_in");
        assertThat(meters.counter("nivas.sms.failed", "provider", "recording", "reason", "PROVIDER_FAILED").count())
                .isEqualTo(1);
    }

    @Test
    void aRejectedRequestIsNotRetried() {
        allowed();
        Recording gateway = new Recording(request -> {
            throw new SmsGatewayException("SMS provider answered HTTP 400", false, null);
        });
        SmsSender sender = sender(gateway, properties(null, "exotel", "otp.sign_in=1107000000000001"));

        assertThatThrownBy(() -> sender.send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE, Kind.OTP))
                .isInstanceOfSatisfying(SmsRefused.class,
                        r -> assertThat(r.reason()).isEqualTo(Reason.PROVIDER_REJECTED));
        assertThat(gateway.requests).hasSize(1);
    }

    @Test
    void noRetryThatCouldNotFinishInsideTheSendBudget() {
        allowed();
        Recording gateway = new Recording(request -> {
            throw new SmsGatewayException("SMS provider unreachable", true, null);
        });
        SmsProperties slow = new SmsProperties(null, "exotel", "https://api.exotel.com", "sid", "key", "token",
                "NIVAS", "1101000000000000", "otp.sign_in=1107000000000001", 2000, 5, 10, null,
                Duration.ofSeconds(1), Duration.ofMillis(1500), Duration.ofSeconds(2), Duration.ofSeconds(4));

        assertThatThrownBy(() -> sender(gateway, slow).send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE,
                Kind.OTP)).isInstanceOf(SmsRefused.class);
        assertThat(gateway.requests).hasSize(1);
    }

    @Test
    void capsBecomeTheirOwnReasons() {
        Recording gateway = new Recording(request -> new SmsResult("sid", "queued"));
        SmsSender sender = sender(gateway, properties(null, "exotel", "otp.sign_in=1107000000000001"));

        when(caps.take(eq("+919876543210"), anyString())).thenReturn(
                new SmsCaps.Decision(SmsCaps.Outcome.DESTINATION_LIMITED, Duration.ofMinutes(20)));
        assertThatThrownBy(() -> sender.send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE, Kind.OTP))
                .isInstanceOfSatisfying(SmsRefused.class, r -> {
                    assertThat(r.reason()).isEqualTo(Reason.DESTINATION_LIMITED);
                    assertThat(r.retryAfter()).isEqualTo(Duration.ofMinutes(20));
                });

        when(caps.take(eq("+919876543210"), anyString())).thenReturn(
                new SmsCaps.Decision(SmsCaps.Outcome.PLATFORM_CAP_REACHED, Duration.ofHours(3)));
        assertThatThrownBy(() -> sender.send(UUID.randomUUID(), "otp.sign_in", "+919876543210", CODE, Kind.OTP))
                .isInstanceOfSatisfying(SmsRefused.class, r -> assertThat(r.reason()).isEqualTo(Reason.PLATFORM_CAP));
        assertThat(gateway.requests).isEmpty();
    }

    @Test
    void theLoggingGatewayShowsTheCodeOnlyWhenAskedAndNeverTheNumber(CapturedOutput output) {
        SmsRequest request = new SmsRequest(UUID.randomUUID(), "+919876543210", null, null, null,
                "482913 is your code", "****** is your code", Kind.OTP, null);

        new LoggingSmsGateway(false).send(request);
        assertThat(output).contains("****** is your code").contains("***210")
                .doesNotContain("482913").doesNotContain("9876543210");

        new LoggingSmsGateway(true).send(request);
        assertThat(output).contains("482913 is your code").doesNotContain("9876543210");
    }

    private void allowed() {
        when(caps.take(anyString(), anyString())).thenReturn(SmsCaps.Decision.ALLOWED);
    }

    private SmsSender sender(SmsGateway gateway, SmsProperties properties) {
        return new SmsSender(gateway, properties, caps, tokens, meters);
    }

    private static SmsProperties properties(String env, String provider, String dltIds) {
        return new SmsProperties(env, provider, "https://api.exotel.com", "sid", "key", "token", "NIVAS",
                "1101000000000000", dltIds, 2000, 5, 10, "https://api.nivas.test/", Duration.ofSeconds(1),
                Duration.ofMillis(100), Duration.ofMillis(10), Duration.ofSeconds(5));
    }

    /** A gateway that records what it was asked to send and answers with {@code answer}. */
    private static final class Recording implements SmsGateway {

        final List<SmsRequest> requests = new ArrayList<>();
        private final Function<SmsRequest, SmsResult> answer;

        Recording(Function<SmsRequest, SmsResult> answer) {
            this.answer = answer;
        }

        @Override
        public SmsResult send(SmsRequest request) {
            requests.add(request);
            return answer.apply(request);
        }

        @Override
        public String name() {
            return "recording";
        }
    }
}
