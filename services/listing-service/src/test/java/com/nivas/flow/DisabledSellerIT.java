package com.nivas.flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;

import com.nivas.contracts.events.EventTypes;
import com.nivas.contracts.events.Topics;
import com.nivas.contracts.events.UserChanged;
import com.nivas.contracts.identity.Role;
import com.nivas.messaging.EventCodec;
import com.nivas.testsupport.Containers;
import com.nivas.testsupport.RequiresDocker;
import com.nivas.testsupport.TestTokens;

import tools.jackson.databind.JsonNode;

/**
 * A disabled seller stays off the site: their access token works for up to 15
 * minutes more, and a moderator can still undo an old takedown, but neither
 * makes a listing public. Each race is run in both orders by holding a row lock
 * that stops the first transaction just before it commits.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({ Containers.Postgres.class, Containers.Kafka.class, Containers.Redis.class })
@ActiveProfiles("test")
@RequiresDocker
class DisabledSellerIT {

    static final Duration TIMEOUT = Duration.ofSeconds(30);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @Autowired
    EventCodec codec;

    RestClient http;
    UUID seller;
    String token;
    String admin;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(HttpStatusCode::isError, (req, res) -> { })
                .build();
        seller = UUID.randomUUID();
        token = TestTokens.bearer(TestTokens.user(seller, Role.OWNER));
        admin = TestTokens.bearer(TestTokens.user(UUID.randomUUID(), Role.ADMIN));
        user(1, true);
    }

    /** The two ways back to live that an archive of the open listings does not see. */
    enum WayBack {
        REPOST(HttpStatus.FORBIDDEN), RESTORE(HttpStatus.CONFLICT);

        final HttpStatus refusal;

        WayBack(HttpStatus refusal) {
            this.refusal = refusal;
        }
    }

    @Test
    void theirTokenNoLongerWritesListingsUntilTheyAreEnabledAgain() {
        UUID expired = expired();
        user(2, false);

        assertRefused(call(HttpMethod.POST, "/api/v1/properties", listingBody(), token));
        assertRefused(call(HttpMethod.PUT, "/api/v1/properties/" + expired, listingBody(), token));
        assertRefused(repost(expired));
        // A listing the archive did not catch: neither submitted nor published.
        set(expired, "DRAFT");
        assertRefused(status(expired, "PENDING_REVIEW"));
        set(expired, "PENDING_REVIEW");
        assertRefused(status(expired, "ACTIVE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM properties WHERE owner_id = ?", Long.class, seller))
                .isEqualTo(1);

        user(3, true);
        assertThat(status(expired, "ACTIVE").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.POST, "/api/v1/properties", listingBody(), token).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void aTakenDownListingIsNotRestoredLive() {
        UUID listing = takenDown();
        user(2, false);

        assertRestoreBlocked(restore(listing));
        assertThat(status(listing)).isEqualTo("ARCHIVED");

        user(3, true);
        assertThat(restore(listing).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(listing)).isEqualTo("ACTIVE");
    }

    @Test
    void aRestoreThatDoesNotGoLiveIsAllowed() {
        UUID listing = live();
        assertThat(status(listing, "SOLD").getStatusCode()).isEqualTo(HttpStatus.OK);
        takeDown(listing);
        user(2, false);

        assertThat(restore(listing).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(listing)).isEqualTo("SOLD");
    }

    /** Disabling archives a held listing and ends the hold, so its reports can still be dismissed. */
    @Test
    void theReportsOnAHeldListingCanStillBeDismissed() {
        UUID listing = held();
        user(2, false);
        assertThat(status(listing)).isEqualTo("ARCHIVED");

        assertThat(dismiss(listing).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(status(listing)).isEqualTo("ARCHIVED");
        assertThat(openReports(listing)).isZero();
    }

    /**
     * A seller disabled before this was recorded: a listing they published
     * afterwards may be live or held. Dismissing does not make it public, and
     * the user republish (the same version again) archives it.
     */
    @Test
    void aRepublishOfTheSameVersionRecordsAnEarlierDisable() {
        user(2, false);
        jdbc.update("UPDATE seller_profiles SET enabled = true WHERE user_id = ?", seller);
        UUID listing = held();
        jdbc.update("UPDATE seller_profiles SET enabled = false WHERE user_id = ?", seller);
        assertRestoreBlocked(dismiss(listing));
        assertThat(openReports(listing)).isEqualTo(1);
        jdbc.update("UPDATE seller_profiles SET enabled = true WHERE user_id = ?", seller);

        send(2, false);
        await().atMost(TIMEOUT).until(() -> status(listing).equals("ARCHIVED"));
        assertRefused(call(HttpMethod.POST, "/api/v1/properties", listingBody(), token));
        assertThat(dismiss(listing).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @ParameterizedTest
    @EnumSource
    void aListingGoingLiveAsTheSellerIsDisabledIsArchived(WayBack way) throws Exception {
        UUID listing = listingFor(way);
        try (RowLock row = new RowLock(listing)) {
            CompletableFuture<ResponseEntity<JsonNode>> goingLive = CompletableFuture.supplyAsync(
                    () -> goLive(way, listing));
            row.awaitBlocked(); // it passed every check and is about to write
            send(2, false);
            await().atMost(TIMEOUT).until(() -> waitingForSeller() || version() == 2);
            row.release();
            assertThat(goingLive.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        await().atMost(TIMEOUT).until(() -> version() == 2);
        assertThat(status(listing)).isEqualTo("ARCHIVED");
        assertThat(jdbc.queryForObject("SELECT closed_reason FROM properties WHERE id = ?", String.class, listing))
                .isEqualTo("SELLER_DISABLED");
    }

    @ParameterizedTest
    @EnumSource
    void aListingGoingLiveWhileTheSellerIsBeingDisabledIsRefused(WayBack way) throws Exception {
        UUID listing = listingFor(way);
        String before = status(listing);
        UUID draft = create();
        try (RowLock row = new RowLock(draft)) {
            send(2, false);
            row.awaitBlocked(); // the archive has chosen its listings and is waiting for this one
            CompletableFuture<ResponseEntity<JsonNode>> goingLive = CompletableFuture.supplyAsync(
                    () -> goLive(way, listing));
            await().atMost(TIMEOUT).until(() -> waitingForSeller() || goingLive.isDone());
            row.release();
            assertThat(goingLive.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(way.refusal);
        }
        await().atMost(TIMEOUT).until(() -> version() == 2);
        assertThat(status(listing)).isEqualTo(before);
        assertThat(status(draft)).isEqualTo("ARCHIVED");
    }

    // -- helpers -------------------------------------------------------------

    /** Another transaction's lock on one listing's row, held until released. */
    private final class RowLock implements AutoCloseable {

        private final Connection connection;
        private final int pid;

        RowLock(UUID listing) throws SQLException {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection.prepareStatement(
                    "SELECT pg_backend_pid() FROM properties WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, listing);
                try (ResultSet row = lock.executeQuery()) {
                    row.next();
                    pid = row.getInt(1);
                }
            }
        }

        void awaitBlocked() {
            await().atMost(TIMEOUT).until(() -> jdbc.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE ? = ANY (pg_blocking_pids(pid))", Long.class,
                    pid) > 0);
        }

        void release() throws SQLException {
            connection.rollback();
        }

        @Override
        public void close() throws SQLException {
            connection.rollback();
            connection.setAutoCommit(true);
            connection.close();
        }
    }

    private boolean waitingForSeller() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                Long.class) > 0;
    }

    private long version() {
        return jdbc.queryForObject("SELECT coalesce(max(source_version), 0) FROM seller_profiles WHERE user_id = ?",
                Long.class, seller);
    }

    /** Sends the account's state and waits until it is applied. */
    private void user(long version, boolean enabled) {
        send(version, enabled);
        await().atMost(TIMEOUT).until(() -> version() == version);
    }

    private void send(long version, boolean enabled) {
        var envelope = codec.envelope(EventTypes.USER_UPDATED, seller.toString(), version,
                new UserChanged(seller, enabled ? seller + "@example.test" : null, "Asha Rao",
                        enabled ? "+919812345678" : null, enabled, Role.OWNER, enabled, enabled, null, null, null));
        kafka.send(Topics.USER, seller.toString(), codec.write(envelope)).join();
    }

    private UUID listingFor(WayBack way) {
        return way == WayBack.REPOST ? expired() : takenDown();
    }

    private ResponseEntity<JsonNode> goLive(WayBack way, UUID listing) {
        return way == WayBack.REPOST ? repost(listing) : restore(listing);
    }

    private UUID create() {
        return UUID.fromString(call(HttpMethod.POST, "/api/v1/properties", listingBody(), token).getBody()
                .get("id").asString());
    }

    private UUID live() {
        UUID listing = create();
        assertThat(status(listing, "PENDING_REVIEW").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(listing, "ACTIVE").getStatusCode()).isEqualTo(HttpStatus.OK);
        return listing;
    }

    private UUID expired() {
        UUID listing = live();
        set(listing, "EXPIRED");
        return listing;
    }

    private UUID takenDown() {
        UUID listing = live();
        takeDown(listing);
        return listing;
    }

    /** Hidden by reports, as three verified reporters would; one report is enough to have something to dismiss. */
    private UUID held() {
        UUID listing = live();
        assertThat(call(HttpMethod.POST, "/api/v1/properties/" + listing + "/reports",
                Map.of("reason", "WRONG_PRICE", "reporterId", UUID.randomUUID().toString()), null).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        jdbc.update("UPDATE properties SET held_for_review_at = now() WHERE id = ?", listing);
        set(listing, "PENDING_REVIEW");
        return listing;
    }

    private void set(UUID listing, String status) {
        jdbc.update("UPDATE properties SET status = ?, version = version + 1 WHERE id = ?", status, listing);
    }

    private void takeDown(UUID listing) {
        assertThat(call(HttpMethod.POST, "/api/v1/admin/listings/" + listing + "/takedown",
                Map.of("reasonCode", "OTHER"), admin).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<JsonNode> restore(UUID listing) {
        return call(HttpMethod.POST, "/api/v1/admin/listings/" + listing + "/restore", null, admin);
    }

    private ResponseEntity<JsonNode> dismiss(UUID listing) {
        return call(HttpMethod.POST, "/api/v1/admin/listings/" + listing + "/reports/dismiss", Map.of(), admin);
    }

    private ResponseEntity<JsonNode> repost(UUID listing) {
        return call(HttpMethod.POST, "/api/v1/properties/" + listing + "/repost", null, token);
    }

    private ResponseEntity<JsonNode> status(UUID listing, String status) {
        return call(HttpMethod.PATCH, "/api/v1/properties/" + listing + "/status", Map.of("status", status), token);
    }

    private String status(UUID listing) {
        return jdbc.queryForObject("SELECT status FROM properties WHERE id = ?", String.class, listing);
    }

    private long openReports(UUID listing) {
        return jdbc.queryForObject("SELECT count(*) FROM listing_reports WHERE property_id = ? AND status = 'OPEN'",
                Long.class, listing);
    }

    private static void assertRefused(ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().get("code").asString()).isEqualTo("seller_disabled");
    }

    private static void assertRestoreBlocked(ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asString()).isEqualTo("publish_check_failed");
        assertThat(response.getBody().get("errors").get(0).get("code").asString()).isEqualTo("seller_disabled");
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String uri, Object body, String authorization) {
        var request = http.method(method).uri(uri);
        if (authorization != null) {
            request = request.header("Authorization", authorization);
        }
        if (body != null) {
            request = request.body(body);
        }
        return request.retrieve().toEntity(JsonNode.class);
    }

    private static Map<String, Object> listingBody() {
        return new HashMap<>(Map.ofEntries(
                Map.entry("title", "Bright 2 BHK near the metro"),
                Map.entry("description", "Sunny flat, quiet street, five minutes from the station."),
                Map.entry("listingType", "RENT"), Map.entry("propertyType", "APARTMENT"),
                Map.entry("price", 40000), Map.entry("bedrooms", 2), Map.entry("bathrooms", 2),
                Map.entry("carpetAreaSqft", 900), Map.entry("city", "Bengaluru"), Map.entry("state", "Karnataka"),
                Map.entry("latitude", 12.97), Map.entry("longitude", 77.59),
                Map.entry("images", List.of(Map.of("url", "https://cdn.test/" + UUID.randomUUID() + ".jpg")))));
    }
}
