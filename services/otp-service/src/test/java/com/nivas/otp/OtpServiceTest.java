package com.nivas.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.core.KafkaTemplate;

import com.nivas.common.exception.RateLimitExceededException;
import com.nivas.common.exception.ServiceUnavailableException;
import com.nivas.contracts.events.Topics;
import com.nivas.messaging.EventCodec;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The pure parts of {@link OtpService}: code format, the stored digest, how
 * script answers are read, and the compensation when delivery fails. Redis is
 * replaced by a recording fake; the Lua scripts themselves are exercised for
 * real in {@code OtpFlowIT}.
 */
class OtpServiceTest {

    private static final String PEPPER = "unit-test-pepper-0123456789abcdefghij";
    private static final String ADDRESS = "+919876543210";

    private final JsonMapper json = JsonMapper.builder().build();
    private RecordingRedis redis;
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final NotificationClient notifications = mock(NotificationClient.class);
    private OtpService service;
    private Locale originalLocale;

    @BeforeEach
    void setUp() {
        originalLocale = Locale.getDefault();
        redis = new RecordingRedis();
        service = service(PEPPER);
    }

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(originalLocale);
    }

    private OtpService service(String pepper) {
        return new OtpService(redis, kafka, new EventCodec(json, "otp-service"),
                new OtpProperties(pepper, Duration.ofMinutes(10), Duration.ofSeconds(30), 5, 5, 10),
                new SimpleMeterRegistry(), notifications);
    }

    // ---- digest ------------------------------------------------------------------------------

    @Test
    void digestIsHmacSha256HexAndDeterministic() {
        String digest = service.digest(OtpPurpose.LOGIN, ADDRESS, "123456");

        assertThat(digest).matches("[0-9a-f]{64}").doesNotContain("123456");
        assertThat(service.digest(OtpPurpose.LOGIN, ADDRESS, "123456")).isEqualTo(digest);
    }

    @Test
    void digestIsBoundToPurposeAddressCodeAndPepper() {
        String base = service.digest(OtpPurpose.LOGIN, ADDRESS, "123456");

        assertThat(Set.of(
                base,
                service.digest(OtpPurpose.VERIFY_PHONE, ADDRESS, "123456"),
                service.digest(OtpPurpose.LOGIN, "+919876543211", "123456"),
                service.digest(OtpPurpose.LOGIN, ADDRESS, "123457"),
                service("another-pepper-0123456789abcdefghijkl").digest(OtpPurpose.LOGIN, ADDRESS, "123456")))
                .as("changing any input changes the digest")
                .hasSize(5);
    }

    // ---- issue -------------------------------------------------------------------------------

    @Test
    void issueStoresOnlyTheDigestOfTheCodeItDelivers() {
        redis.answer = List.of(1L, 0L);

        OtpService.Issued issued = service.issue(OtpPurpose.LOGIN, ADDRESS, null);

        assertThat(issued.resendAfterSeconds()).isEqualTo(30);
        assertThat(issued.expiresInSeconds()).isEqualTo(600);

        String code = smsCodes().getFirst();
        assertThat(code).matches("[0-9]{6}");
        verify(kafka, never()).send(anyString(), anyString(), anyString());

        Call call = redis.calls.getFirst();
        assertThat(call.keys()).containsExactly(
                "nivas:otp:code:LOGIN:" + ADDRESS,
                "nivas:otp:cooldown:LOGIN:" + ADDRESS,
                "nivas:otp:quota:h:" + ADDRESS,
                "nivas:otp:quota:d:" + ADDRESS);
        // digest, ttl, cooldown, hourly, daily — and never the code in clear.
        assertThat(call.args()).containsExactly(
                service.digest(OtpPurpose.LOGIN, ADDRESS, code), "600", "30", "5", "10");
    }

    @Test
    void anSmsCodeGoesSynchronouslyToNotificationServiceUnderItsContractName() {
        redis.answer = List.of(1L, 0L);

        service.issue(OtpPurpose.LOGIN, ADDRESS, "sms");
        service.issue(OtpPurpose.VERIFY_PHONE, ADDRESS, null);

        ArgumentCaptor<String> dedupe = ArgumentCaptor.forClass(String.class);
        verify(notifications).sendOtp(eq(OtpPurpose.LOGIN), eq("SMS"), eq(ADDRESS), anyString(), dedupe.capture(),
                eq(10L));
        verify(notifications).sendOtp(eq(OtpPurpose.VERIFY_PHONE), eq("SMS"), eq(ADDRESS), anyString(),
                anyString(), eq(10L));
        assertThat(dedupe.getValue()).startsWith("otp:LOGIN:").doesNotContain(ADDRESS);
        assertThat(NotificationClient.wireName(OtpPurpose.LOGIN)).isEqualTo("SIGN_IN");
        assertThat(OtpService.template(OtpPurpose.LOGIN)).isEqualTo("otp.sign_in");
        assertThat(OtpService.template(OtpPurpose.LEAD_CONTACT)).isEqualTo("otp.lead_contact");
    }

    @Test
    void anEmailCodeKeepsTheQueuedPath() {
        redis.answer = List.of(1L, 0L);
        when(kafka.send(eq(Topics.NOTIFICATION), eq(ADDRESS), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        service.issue(OtpPurpose.VERIFY_PHONE, ADDRESS, "EMAIL");

        JsonNode envelope = deliveredEnvelope();
        assertThat(envelope.get("type").asString()).isEqualTo("notification.requested");
        JsonNode payload = envelope.get("payload");
        assertThat(payload.get("template").asString()).isEqualTo("otp.verify_phone");
        assertThat(payload.get("address").asString()).isEqualTo(ADDRESS);
        assertThat(payload.get("channel").asString()).isEqualTo("EMAIL");
        assertThat(payload.get("params").get("expiresInMinutes").asString()).isEqualTo("10");
        assertThat(payload.get("dedupeKey").asString()).startsWith("otp:VERIFY_PHONE:").doesNotContain(ADDRESS);
        verify(notifications, never()).sendOtp(any(), anyString(), anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.anyLong());
    }

    /**
     * Regression: the code used to be formatted with the JVM's default locale, so
     * on a host whose default is e.g. Marathi, Bengali or Arabic it came out in
     * that script's digits — which the {@code ^[0-9]{6}$} check on the way back in
     * rejects, so nobody could ever sign in.
     */
    @Test
    void codeIsAsciiDigitsWhateverTheDefaultLocale() {
        redis.answer = List.of(1L, 0L);

        for (String tag : List.of("mr-IN", "bn-IN", "ar-EG")) {
            Locale.setDefault(Locale.forLanguageTag(tag));
            redis.calls.clear();
            service.issue(OtpPurpose.LOGIN, ADDRESS, "SMS");
        }

        assertThat(smsCodes()).hasSize(3).allSatisfy(code -> assertThat(code).matches("[0-9]{6}"));
    }

    @Test
    void codesAreNotRepeatedAcrossIssues() {
        redis.answer = List.of(1L, 0L);

        Set<String> digests = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            redis.calls.clear();
            service.issue(OtpPurpose.LOGIN, ADDRESS, "SMS");
            digests.add((String) redis.calls.getFirst().args().getFirst());
        }
        // 200 draws from a million: a collision is possible (~2%), a handful is not.
        assertThat(digests).hasSizeGreaterThan(195);
    }

    @Test
    void refusalCarriesTheScriptsRetryAfterAndSendsNothing() {
        redis.answer = List.of(0L, "cooldown", 17L);

        assertThatThrownBy(() -> service.issue(OtpPurpose.LOGIN, ADDRESS, "SMS"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        ex -> assertThat(ex.getRetryAfter()).isEqualTo(Duration.ofSeconds(17)));
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        verifyNoInteractions(notifications);
    }

    @Test
    void anSmsThatDidNotGoOutIsSmsUnavailableAndCostsNothing() {
        redis.answer = List.of(1L, 0L);
        doThrow(new NotificationClient.Refused(false, null, "provider down")).when(notifications)
                .sendOtp(any(), anyString(), anyString(), anyString(), anyString(),
                        org.mockito.ArgumentMatchers.anyLong());

        assertThatThrownBy(() -> service.issue(OtpPurpose.LOGIN, ADDRESS, "SMS"))
                .isInstanceOfSatisfying(SmsUnavailableException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("sms_unavailable"));
        assertUndone();
    }

    /** BE3-20: WhatsApp goes the synchronous way too; while it is off the answer is channel_unavailable. */
    @Test
    void aWhatsAppCodeGoesSynchronouslyAndIsChannelUnavailableWhileWhatsAppIsOff() {
        redis.answer = List.of(1L, 0L);

        service.issue(OtpPurpose.LOGIN, ADDRESS, "whatsapp");

        verify(notifications).sendOtp(eq(OtpPurpose.LOGIN), eq("WHATSAPP"), eq(ADDRESS), anyString(), anyString(),
                eq(10L));
        verify(kafka, never()).send(anyString(), anyString(), anyString());

        redis.calls.clear();
        doThrow(NotificationClient.Refused.onUnavailableChannel()).when(notifications)
                .sendOtp(any(), anyString(), anyString(), anyString(), anyString(),
                        org.mockito.ArgumentMatchers.anyLong());
        assertThatThrownBy(() -> service.issue(OtpPurpose.LOGIN, ADDRESS, "WHATSAPP"))
                .isInstanceOfSatisfying(ChannelUnavailableException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("channel_unavailable");
                    assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
                });
        assertUndone();
    }

    @Test
    void aDestinationLimitFromNotificationServiceIsARateLimitAndCostsNothing() {
        redis.answer = List.of(1L, 0L);
        doThrow(new NotificationClient.Refused(true, Duration.ofSeconds(1234), "destination_limited"))
                .when(notifications).sendOtp(any(), anyString(), anyString(), anyString(), anyString(),
                        org.mockito.ArgumentMatchers.anyLong());

        assertThatThrownBy(() -> service.issue(OtpPurpose.LOGIN, ADDRESS, "SMS"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        ex -> assertThat(ex.getRetryAfter()).isEqualTo(Duration.ofSeconds(1234)));
        assertUndone();
    }

    @Test
    void failedDeliveryUndoesTheIssueSoTheUserCanRetryAtNoCost() {
        redis.answer = List.of(1L, 0L);
        when(kafka.send(eq(Topics.NOTIFICATION), eq(ADDRESS), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(() -> service.issue(OtpPurpose.LOGIN, ADDRESS, "EMAIL"))
                .isInstanceOf(ServiceUnavailableException.class);
        assertUndone();
    }

    private void assertUndone() {
        // The second script call is the undo, with the same keys (code, cooldown,
        // both quotas) and the digest of the code that was issued.
        assertThat(redis.calls).hasSize(2);
        assertThat(redis.calls.get(1).keys()).isEqualTo(redis.calls.get(0).keys());
        assertThat(redis.calls.get(1).args()).containsExactly(redis.calls.get(0).args().get(0));
    }

    // ---- verify ------------------------------------------------------------------------------

    @Test
    void verifySendsTheCandidateDigestAndReadsTheOutcome() {
        redis.answer = List.of(1L, 3L);
        assertThat(service.verify(OtpPurpose.LOGIN, ADDRESS, "654321"))
                .isEqualTo(new OtpService.Verification(true, 3));
        assertThat(redis.calls.getFirst().keys()).containsExactly("nivas:otp:code:LOGIN:" + ADDRESS);
        assertThat(redis.calls.getFirst().args())
                .containsExactly(service.digest(OtpPurpose.LOGIN, ADDRESS, "654321"), "5");

        redis.answer = List.of(0L, 2L);
        assertThat(service.verify(OtpPurpose.LOGIN, ADDRESS, "000000"))
                .isEqualTo(new OtpService.Verification(false, 2));

        redis.answer = List.of(-1L, 0L);
        assertThat(service.verify(OtpPurpose.LOGIN, ADDRESS, "000000"))
                .isEqualTo(new OtpService.Verification(false, 0));

        redis.answer = null;
        assertThat(service.verify(OtpPurpose.LOGIN, ADDRESS, "000000").verified()).isFalse();
    }

    private List<String> smsCodes() {
        ArgumentCaptor<String> codes = ArgumentCaptor.forClass(String.class);
        verify(notifications, org.mockito.Mockito.atLeastOnce()).sendOtp(any(), anyString(), anyString(),
                codes.capture(), anyString(), org.mockito.ArgumentMatchers.anyLong());
        return codes.getAllValues();
    }

    private JsonNode deliveredEnvelope() {
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(kafka).send(eq(Topics.NOTIFICATION), eq(ADDRESS), sent.capture());
        return json.readTree(sent.getValue());
    }

    private record Call(List<String> keys, List<Object> args) {
    }

    /** Records script calls and answers with a canned result. */
    private static final class RecordingRedis extends StringRedisTemplate {

        final List<Call> calls = new ArrayList<>();
        final List<Collection<String>> deleted = new ArrayList<>();
        List<?> answer;

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            calls.add(new Call(List.copyOf(keys), Arrays.asList(args)));
            return (T) answer;
        }

        @Override
        public Long delete(Collection<String> keys) {
            deleted.add(List.copyOf(keys));
            return (long) keys.size();
        }
    }
}
