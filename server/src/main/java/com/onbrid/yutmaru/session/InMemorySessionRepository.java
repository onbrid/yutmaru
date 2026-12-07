package com.onbrid.yutmaru.session;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

/** Process-local adapter. Keys contain only SHA-256 token digests. */
@Repository
@Profile("!db")
public class InMemorySessionRepository implements SessionRepository {
    private final Map<Digest, Row> rows = new HashMap<>();

    @Override
    public synchronized void create(byte[] tokenDigest, long userId, Instant createdAt, Instant expiresAt) {
        validate(tokenDigest, userId, createdAt, expiresAt);
        Digest key = new Digest(tokenDigest);
        if (rows.putIfAbsent(key, new Row(userId, createdAt, expiresAt, null)) != null) {
            throw new IllegalStateException("session digest collision");
        }
    }

    @Override
    public synchronized Optional<AuthenticatedSession> findActive(byte[] tokenDigest, Instant now) {
        if (!validDigest(tokenDigest) || now == null) return Optional.empty();
        Row row = rows.get(new Digest(tokenDigest));
        if (row == null || row.revokedAt != null || !row.expiresAt.isAfter(now)) return Optional.empty();
        return Optional.of(new AuthenticatedSession(row.userId, row.createdAt, row.expiresAt));
    }

    @Override
    public synchronized void revoke(byte[] tokenDigest, Instant revokedAt) {
        if (!validDigest(tokenDigest) || revokedAt == null) return;
        Digest key = new Digest(tokenDigest);
        Row row = rows.get(key);
        if (row != null && row.revokedAt == null) {
            rows.put(key, new Row(row.userId, row.createdAt, row.expiresAt, revokedAt));
        }
    }

    private static void validate(byte[] digest, long userId, Instant createdAt, Instant expiresAt) {
        if (!validDigest(digest)) throw new IllegalArgumentException("tokenDigest must be 32 bytes");
        if (userId <= 0) throw new IllegalArgumentException("userId must be positive");
        if (createdAt == null || expiresAt == null || !expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("session timestamps are invalid");
        }
    }

    private static boolean validDigest(byte[] digest) { return digest != null && digest.length == 32; }

    private record Row(long userId, Instant createdAt, Instant expiresAt, Instant revokedAt) { }

    private static final class Digest {
        private final byte[] value;
        private Digest(byte[] value) { this.value = Arrays.copyOf(value, value.length); }
        @Override public boolean equals(Object other) {
            return other instanceof Digest digest && Arrays.equals(value, digest.value);
        }
        @Override public int hashCode() { return Arrays.hashCode(value); }
    }
}
