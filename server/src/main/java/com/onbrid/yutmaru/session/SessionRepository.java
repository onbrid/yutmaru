package com.onbrid.yutmaru.session;

import java.time.Instant;
import java.util.Optional;

public interface SessionRepository {
    void create(byte[] tokenDigest, long userId, Instant createdAt, Instant expiresAt);

    Optional<AuthenticatedSession> findActive(byte[] tokenDigest, Instant now);

    void revoke(byte[] tokenDigest, Instant revokedAt);
}
