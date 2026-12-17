package com.nivas.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code password_reset_tokens}: the live reset links and codes, by hash.
 *
 * <p>Every read that may lead to spending a token locks its row
 * ({@code FOR UPDATE}), so two concurrent resets with one link cannot both
 * succeed, and two concurrent wrong codes cannot both slip under the attempt limit.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class PasswordResetTokens {

    public enum Channel {
        EMAIL,
        SMS
    }

    /** A live (unspent, unexpired) token row, locked for the caller's transaction. */
    public record Live(UUID id, UUID userId, String secretHash, int attempts) {
    }

    private final JdbcTemplate jdbc;

    public PasswordResetTokens(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Spends every live token of this kind, so only the newest request works. */
    public void supersede(UUID userId, Channel channel, Instant now) {
        jdbc.update("""
                UPDATE password_reset_tokens SET used_at = ?
                WHERE user_id = ? AND channel = ? AND used_at IS NULL
                """, Timestamp.from(now), userId, channel.name());
    }

    public UUID insert(UUID userId, Channel channel, String secretHash, Instant now, Instant expiresAt) {
        return jdbc.queryForObject("""
                INSERT INTO password_reset_tokens (user_id, channel, secret_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, userId, channel.name(), secretHash, Timestamp.from(now), Timestamp.from(expiresAt));
    }

    /** The live link token with this hash. */
    public Optional<Live> lockLiveEmailToken(String secretHash, Instant now) {
        return first(jdbc.query("""
                SELECT id, user_id, secret_hash, attempts FROM password_reset_tokens
                WHERE secret_hash = ? AND channel = 'EMAIL' AND used_at IS NULL AND expires_at > ?
                FOR UPDATE
                """, (rs, i) -> new Live(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getInt(4)), secretHash, Timestamp.from(now)));
    }

    /** The account's newest live code. */
    public Optional<Live> lockLiveSmsCode(UUID userId, Instant now) {
        return first(jdbc.query("""
                SELECT id, user_id, secret_hash, attempts FROM password_reset_tokens
                WHERE user_id = ? AND channel = 'SMS' AND used_at IS NULL AND expires_at > ?
                ORDER BY created_at DESC LIMIT 1
                FOR UPDATE
                """, (rs, i) -> new Live(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getInt(4)), userId, Timestamp.from(now)));
    }

    /** Counts a wrong code; spends the row once the limit is reached. */
    public void recordWrongCode(UUID id, int maxAttempts, Instant now) {
        jdbc.update("""
                UPDATE password_reset_tokens
                SET attempts = attempts + 1,
                    used_at = CASE WHEN attempts + 1 >= ? THEN ? ELSE used_at END
                WHERE id = ?
                """, maxAttempts, Timestamp.from(now), id);
    }

    /** Spends one token and every other live token of the account: a reset ends all pending ones. */
    public void spendAll(UUID userId, Instant now) {
        jdbc.update("UPDATE password_reset_tokens SET used_at = ? WHERE user_id = ? AND used_at IS NULL",
                Timestamp.from(now), userId);
    }

    private static <T> Optional<T> first(List<T> rows) {
        return rows.stream().findFirst();
    }
}
