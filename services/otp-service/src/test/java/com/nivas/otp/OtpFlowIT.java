package com.nivas.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;
import org.testcontainers.kafka.KafkaContainer;

import com.nivas.contracts.events.Topics;
import com.nivas.contracts.identity.Role;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * otp-service against real Redis (the Lua scripts are the logic) and real
 * Kafka (the only way a code leaves the service, so it is also how this test
 * learns the code — exactly as notification-service would).
 *
 * <p>Every test uses its own random number, so tests share the containers
 * without sharing state. Where a test needs time to pass (cooldown, the hourly
 * window, expiry) it shortens the relevant key's TTL rather than sleeping.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Redis.class, Containers.Kafka.class })
@ActiveProfiles("test")
@RequiresDocker
class OtpFlowIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SERVICE = TestTokens.bearer(TestTokens.service("identity-service"));

    /** Every notification seen so far, per address, oldest first. Shared across tests. */
    private static final Map<String, Deque<JsonNode>> NOTIFICATIONS = new ConcurrentHashMap<>();
    private static KafkaConsumer<String, String> consumer;

    @LocalServerPort
    int port;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    KafkaContainer kafka;

    RestClient http;
    String phone;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        phone = "+9198" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        if (consumer == null) {
            consumer = consumer(kafka.getBootstrapServers());
        }
    }

    @AfterAll
    static void closeConsumer() {
        if (consumer != null) {
            consumer.close();
            consumer = null;
        }
    }

    @Test
    void issueThenVerifyOnce() {
        ResponseEntity<JsonNode> sent = send("LOGIN", phone);
        assertThat(sent.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(sent.getBody().get("resendAfterSeconds").asLong()).isEqualTo(30);
        assertThat(sent.getBody().get("expiresInSeconds").asLong()).isEqualTo(600);

        JsonNode notification = awaitNotification(phone);
        JsonNode payload = notification.get("payload");
        assertThat(notification.get("type").asString()).isEqualTo("notification.requested");
        assertThat(notification.get("producer").asString()).isEqualTo("otp-service");
        assertThat(payload.get("template").asString()).isEqualTo("otp.login");
        assertThat(payload.get("channel").asString()).isEqualTo("SMS");
        assertThat(payload.get("address").asString()).isEqualTo(phone);
        String code = payload.get("params").get("code").asString();
        assertThat(code).matches("[0-9]{6}");

        // Stored as a 10-minute HMAC with an attempt counter; the code itself is nowhere in Redis.
        String key = codeKey("LOGIN", phone);
        Map<Object, Object> stored = redis.opsForHash().entries(key);
        assertThat(stored).containsEntry("attempts", "0");
        assertThat((String) stored.get("digest")).matches("[0-9a-f]{64}").doesNotContain(code);
        assertThat(redis.getExpire(key)).isBetween(590L, 600L);
        assertThat(redis.getExpire(cooldownKey("LOGIN", phone))).isBetween(25L, 30L);

        JsonNode ok = verify("LOGIN", phone, code).getBody();
        assertThat(ok.get("verified").asBoolean()).isTrue();
        assertThat(ok.get("attemptsRemaining").asInt()).isEqualTo(4);
        assertThat(redis.hasKey(key)).isFalse();

        // Single use: the same correct code a second time is refused.
        assertThat(verify("LOGIN", phone, code).getBody().get("verified").asBoolean()).isFalse();
    }

    @Test
    void wrongCodesSpendAttemptsAndTheFifthLocksTheCodeOut() {
        send("LOGIN", phone);
        String code = awaitCode(phone);
        String wrong = otherThan(code);

        for (int remaining = 4; remaining >= 0; remaining--) {
            JsonNode body = verify("LOGIN", phone, wrong).getBody();
            assertThat(body.get("verified").asBoolean()).isFalse();
            assertThat(body.get("attemptsRemaining").asInt()).isEqualTo(remaining);
        }

        assertThat(redis.hasKey(codeKey("LOGIN", phone))).as("locked out: code destroyed").isFalse();
        assertThat(verify("LOGIN", phone, code).getBody().get("verified").asBoolean())
                .as("the right code after lockout").isFalse();
    }

    @Test
    void rightCodeWithinTheBudgetStillWorks() {
        send("LOGIN", phone);
        String code = awaitCode(phone);

        verify("LOGIN", phone, otherThan(code));
        verify("LOGIN", phone, otherThan(code));
        JsonNode body = verify("LOGIN", phone, code).getBody();

        assertThat(body.get("verified").asBoolean()).isTrue();
        assertThat(body.get("attemptsRemaining").asInt()).isEqualTo(2);
    }

    @Test
    void resendInsideTheCooldownIsRefusedAndTheFirstCodeSurvives() {
        send("LOGIN", phone);
        String code = awaitCode(phone);

        ResponseEntity<JsonNode> again = send("LOGIN", phone);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Long.parseLong(again.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1L, 30L);

        // The refused request neither replaced the code nor reset its attempts.
        assertThat(verify("LOGIN", phone, code).getBody().get("verified").asBoolean()).isTrue();
    }

    @Test
    void codesAreBoundToTheirPurpose() {
        send("LOGIN", phone);
        String loginCode = awaitCode(phone);

        // The cooldown is per purpose, so a different flow is not blocked...
        assertThat(send("VERIFY_PHONE", phone).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String verifyCode = awaitCode(phone);

        // ...and neither code is accepted for the other purpose.
        if (!loginCode.equals(verifyCode)) {
            assertThat(verify("VERIFY_PHONE", phone, loginCode).getBody().get("verified").asBoolean()).isFalse();
        }
        assertThat(verify("LEAD_CONTACT", phone, loginCode).getBody().get("verified").asBoolean()).isFalse();
        assertThat(verify("LOGIN", phone, loginCode).getBody().get("verified").asBoolean()).isTrue();
        assertThat(verify("VERIFY_PHONE", phone, verifyCode).getBody().get("verified").asBoolean()).isTrue();
    }

    @Test
    void aNewCodeReplacesTheOldOne() {
        send("LOGIN", phone);
        String first = awaitCode(phone);
        verify("LOGIN", phone, otherThan(first)); // spend an attempt on the old code

        elapseCooldown("LOGIN", phone);
        assertThat(send("LOGIN", phone).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String second = awaitCode(phone);
        assertThat(redis.opsForHash().get(codeKey("LOGIN", phone), "attempts")).isEqualTo("0");

        if (!first.equals(second)) {
            assertThat(verify("LOGIN", phone, first).getBody().get("verified").asBoolean()).isFalse();
        }
        assertThat(verify("LOGIN", phone, second).getBody().get("verified").asBoolean()).isTrue();
    }

    @Test
    void anExpiredCodeFails() {
        send("LOGIN", phone);
        String code = awaitCode(phone);

        redis.expire(codeKey("LOGIN", phone), Duration.ofMillis(1));
        await().atMost(TIMEOUT).until(() -> !redis.hasKey(codeKey("LOGIN", phone)));

        assertThat(verify("LOGIN", phone, code).getBody().get("verified").asBoolean()).isFalse();
    }

    @Test
    void aCodeThatWasNeverSentFails() {
        JsonNode body = verify("LOGIN", phone, "123456").getBody();
        assertThat(body.get("verified").asBoolean()).isFalse();
        assertThat(body.get("attemptsRemaining").asInt()).isZero();
    }

    @Test
    void hourlyThenDailyQuotasAreEnforcedPerAddress() {
        // Hourly limit 5. Purposes share the quota, so alternate them for good measure.
        List<String> purposes = List.of("LOGIN", "VERIFY_PHONE", "LEAD_CONTACT");
        for (int i = 0; i < 5; i++) {
            String purpose = purposes.get(i % 3);
            elapseCooldown(purpose, phone);
            assertThat(send(purpose, phone).getStatusCode()).as("issue %d", i + 1).isEqualTo(HttpStatus.ACCEPTED);
        }
        elapseCooldown("LOGIN", phone);
        ResponseEntity<JsonNode> hourly = send("LOGIN", phone);
        assertThat(hourly.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Long.parseLong(hourly.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(3000L, 3600L);

        // An hour passes: five more, which reaches the daily limit of 10.
        redis.delete(quotaKey("h", phone));
        for (int i = 0; i < 5; i++) {
            elapseCooldown("LOGIN", phone);
            assertThat(send("LOGIN", phone).getStatusCode()).as("issue %d", i + 6).isEqualTo(HttpStatus.ACCEPTED);
        }
        redis.delete(quotaKey("h", phone));
        elapseCooldown("LOGIN", phone);
        ResponseEntity<JsonNode> daily = send("LOGIN", phone);
        assertThat(daily.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(Long.parseLong(daily.getHeaders().getFirst(HttpHeaders.RETRY_AFTER))).isGreaterThan(3600L);
        assertThat(redis.opsForValue().get(quotaKey("d", phone))).isEqualTo("10");

        // Another number is unaffected.
        String other = phone.substring(0, phone.length() - 1) + (phone.endsWith("0") ? "1" : "0");
        assertThat(send("LOGIN", other).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void parallelVerifiesOfTheRightCodeSucceedExactlyOnce() throws Exception {
        send("LOGIN", phone);
        String code = awaitCode(phone);

        List<Boolean> outcomes = inParallel(16, () -> verify("LOGIN", phone, code).getBody()
                .get("verified").asBoolean());

        assertThat(outcomes).filteredOn(Boolean::booleanValue).hasSize(1);
    }

    @Test
    void parallelSendsIssueExactlyOneCode() throws Exception {
        List<HttpStatusCode> statuses = inParallel(12, () -> send("LOGIN", phone).getStatusCode());

        assertThat(statuses).filteredOn(HttpStatus.ACCEPTED::equals).hasSize(1);
        assertThat(statuses).filteredOn(HttpStatus.TOO_MANY_REQUESTS::equals).hasSize(11);
        assertThat(redis.opsForValue().get(quotaKey("h", phone))).isEqualTo("1");
    }

    @Test
    void onlyServicesMayCall() {
        Map<String, String> body = Map.of("purpose", "LOGIN", "address", phone);

        assertThat(http.post().uri("/internal/otp/send").body(body).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.post().uri("/internal/otp/send")
                .header("Authorization", TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN)))
                .body(body).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.post().uri("/internal/otp/send")
                .header("Authorization", TestTokens.bearer(TestTokens.refresh(UUID.randomUUID())))
                .body(body).retrieve().toBodilessEntity().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(redis.hasKey(codeKey("LOGIN", phone))).isFalse();
    }

    @Test
    void malformedRequestsAreRejected() {
        assertThat(verify("LOGIN", phone, "12ab56").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(verify("LOGIN", phone, "1234567").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(http.post().uri("/internal/otp/send").header("Authorization", SERVICE)
                .body(Map.of("address", phone)).retrieve().toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(http.post().uri("/internal/otp/send").header("Authorization", SERVICE)
                .body(Map.of("purpose", "NOT_A_PURPOSE", "address", phone)).retrieve().toBodilessEntity()
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---- helpers -----------------------------------------------------------------------------

    /**
     * The undo script that runs when a code could not be handed to delivery.
     * Run directly against Redis: making Kafka fail mid-test would take the
     * broker away from every other test in the class.
     */
    @Test
    void undoingAFailedSendGivesBackTheCooldownAndTheQuota() {
        assertThat(send("LOGIN", phone).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String code = awaitCode(phone);
        String codeKey = "nivas:otp:code:LOGIN:" + phone;
        String digest = (String) redis.opsForHash().get(codeKey, "digest");
        List<String> keys = List.of(codeKey, cooldownKey("LOGIN", phone), quotaKey("h", phone), quotaKey("d", phone));

        var undo = new org.springframework.data.redis.core.script.DefaultRedisScript<List>();
        undo.setLocation(new org.springframework.core.io.ClassPathResource("redis/otp-unissue.lua"));
        undo.setResultType(List.class);

        // A digest that is not the stored one leaves the code alone.
        redis.execute(undo, keys, "not-the-digest");
        assertThat(redis.hasKey(codeKey)).isTrue();
        // Put the cooldown back for the real undo.
        redis.opsForValue().set(cooldownKey("LOGIN", phone), "1", Duration.ofSeconds(30));
        assertThat(redis.opsForValue().get(quotaKey("h", phone))).isEqualTo("0");

        // Reset to the state right after one issue, then undo it for real.
        redis.opsForValue().set(quotaKey("h", phone), "1", Duration.ofHours(1));
        redis.opsForValue().set(quotaKey("d", phone), "1", Duration.ofDays(1));
        redis.execute(undo, keys, digest);

        assertThat(redis.hasKey(codeKey)).isFalse();
        assertThat(redis.hasKey(cooldownKey("LOGIN", phone))).isFalse();
        assertThat(redis.opsForValue().get(quotaKey("h", phone))).isEqualTo("0");
        assertThat(redis.getExpire(quotaKey("h", phone))).isPositive();
        assertThat(code).matches("[0-9]{6}");

        // A window that has already ended is not resurrected as a counter at -1.
        redis.delete(quotaKey("d", phone));
        redis.execute(undo, keys, digest);
        assertThat(redis.hasKey(quotaKey("d", phone))).isFalse();

        // And the user can ask again straight away.
        assertThat(send("LOGIN", phone).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    private ResponseEntity<JsonNode> send(String purpose, String address) {
        return http.post().uri("/internal/otp/send").header("Authorization", SERVICE)
                .body(Map.of("purpose", purpose, "address", address, "channel", "SMS"))
                .retrieve().toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> verify(String purpose, String address, String code) {
        return http.post().uri("/internal/otp/verify").header("Authorization", SERVICE)
                .body(Map.of("purpose", purpose, "address", address, "code", code))
                .retrieve().toEntity(JsonNode.class);
    }

    private static String codeKey(String purpose, String address) {
        return "nivas:otp:code:" + purpose + ":" + address;
    }

    private static String cooldownKey(String purpose, String address) {
        return "nivas:otp:cooldown:" + purpose + ":" + address;
    }

    private static String quotaKey(String window, String address) {
        return "nivas:otp:quota:" + window + ":" + address;
    }

    /** Stands in for 30 seconds passing. */
    private void elapseCooldown(String purpose, String address) {
        redis.delete(cooldownKey(purpose, address));
    }

    private static String otherThan(String code) {
        return code.equals("000000") ? "111111" : "000000";
    }

    private static <T> List<T> inParallel(int n, java.util.concurrent.Callable<T> task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static String awaitCode(String address) {
        return awaitNotification(address).get("payload").get("params").get("code").asString();
    }

    /** The oldest notification for {@code address} not yet taken by this test. */
    private static JsonNode awaitNotification(String address) {
        await().atMost(TIMEOUT).until(() -> {
            for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                NOTIFICATIONS.computeIfAbsent(record.key(), k -> new ArrayDeque<>())
                        .addLast(JSON.readTree(record.value()));
            }
            Deque<JsonNode> queue = NOTIFICATIONS.get(address);
            return queue != null && !queue.isEmpty();
        });
        return NOTIFICATIONS.get(address).pollFirst();
    }

    private static KafkaConsumer<String, String> consumer(String bootstrapServers) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "otp-flow-it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.METADATA_MAX_AGE_CONFIG, "500");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        KafkaConsumer<String, String> created = new KafkaConsumer<>(props);
        created.subscribe(List.of(Topics.NOTIFICATION));
        return created;
    }
}
