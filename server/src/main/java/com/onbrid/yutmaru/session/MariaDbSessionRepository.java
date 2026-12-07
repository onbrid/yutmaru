package com.onbrid.yutmaru.session;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.Optional;
import java.util.TimeZone;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@Profile("db")
public class MariaDbSessionRepository implements SessionRepository {
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");
    private final JdbcTemplate jdbc;

    public MariaDbSessionRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public void create(byte[] tokenDigest, long userId, java.time.Instant createdAt, java.time.Instant expiresAt) {
        if (tokenDigest == null || tokenDigest.length != 32) {
            throw new IllegalArgumentException("tokenDigest must be 32 bytes");
        }
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO app_session (token_digest, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)");
            statement.setBytes(1, tokenDigest);
            statement.setLong(2, userId);
            statement.setTimestamp(3, Timestamp.from(createdAt), utcCalendar());
            statement.setTimestamp(4, Timestamp.from(expiresAt), utcCalendar());
            return statement;
        });
    }

    @Override
    public Optional<AuthenticatedSession> findActive(byte[] tokenDigest, java.time.Instant now) {
        if (tokenDigest == null || tokenDigest.length != 32 || now == null) return Optional.empty();
        return jdbc.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "SELECT user_id, created_at, expires_at FROM app_session "
                            + "WHERE token_digest = ? AND revoked_at IS NULL AND expires_at > ?");
            statement.setBytes(1, tokenDigest);
            statement.setTimestamp(2, timestamp(now), utcCalendar());
            return statement;
        }, (row, index) -> new AuthenticatedSession(row.getLong("user_id"),
                row.getTimestamp("created_at", utcCalendar()).toInstant(),
                row.getTimestamp("expires_at", utcCalendar()).toInstant())).stream().findFirst();
    }

    @Override
    public void revoke(byte[] tokenDigest, java.time.Instant revokedAt) {
        if (tokenDigest == null || tokenDigest.length != 32 || revokedAt == null) return;
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "UPDATE app_session SET revoked_at = ? WHERE token_digest = ? AND revoked_at IS NULL");
            statement.setTimestamp(1, Timestamp.from(revokedAt), utcCalendar());
            statement.setBytes(2, tokenDigest);
            return statement;
        });
    }

    private static Timestamp timestamp(java.time.Instant value) { return Timestamp.from(value); }

    private static Calendar utcCalendar() { return Calendar.getInstance(UTC); }
}
