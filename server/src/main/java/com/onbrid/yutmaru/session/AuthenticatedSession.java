package com.onbrid.yutmaru.session;

import java.time.Instant;

/** Safe session identity returned after token verification. It contains no bearer credential. */
public record AuthenticatedSession(long userId, Instant createdAt, Instant expiresAt) {
    public AuthenticatedSession {
        if (userId <= 0) throw new IllegalArgumentException("userId must be positive");
        if (createdAt == null || expiresAt == null || !expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("session timestamps are invalid");
        }
    }
}
