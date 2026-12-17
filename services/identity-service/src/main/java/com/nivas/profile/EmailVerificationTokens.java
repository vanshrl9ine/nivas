package com.nivas.profile;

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
 * {@code email_verification_tokens} (BE3-16): the address waiting to be
 * confirmed, by the hash of its link token. A live row is locked when read
 * for spending, so one link cannot be used twice concurrently.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class EmailVerificationTokens {

    /** A live (unspent, unexpired) link, locked for the caller's transaction. */
    public record Live(UUID id, UUID userId, String email) {
    }

    private final JdbcTemplate jdbc;

    public EmailVerificationTokens(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Spends the account's live links, so only the newest request works. */
    public void supersede(UUID userId, Instant now) {
        jdbc.update("UPDATE email_verification_tokens SET used_at = ? WHERE user_id = ? AND used_at IS NULL",
                Timestamp.from(now), userId);
    }

    public UUID insert(UUID userId, String email, String secretHash, Instant now, Instant expiresAt) {
        return jdbc.queryForObject("""
                INSERT INTO email_verification_tokens (user_id, email, secret_hash, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?) RETURNING id
                """, UUID.class, userId, email, secretHash, Timestamp.from(now), Timestamp.from(expiresAt));
    }

    public Optional<Live> lockLive(String secretHash, Instant now) {
        List<Live> rows = jdbc.query("""
                SELECT id, user_id, email::text FROM email_verification_tokens
                WHERE secret_hash = ? AND used_at IS NULL AND expires_at > ?
                FOR UPDATE
                """, (rs, i) -> new Live(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)),
                secretHash, Timestamp.from(now));
        return rows.stream().findFirst();
    }
}
