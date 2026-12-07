package com.onbrid.yutmaru.session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class SessionService {
    public static final Duration ABSOLUTE_TTL = Duration.ofDays(7);
    private static final int TOKEN_BYTES = 32;
    private static final int DIGEST_BYTES = 32;
    private static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";

    private final SessionRepository repository;
    private final SecureRandom random;
    private final Clock clock;

    @Autowired
    public SessionService(SessionRepository repository, Clock sessionClock) {
        this(repository, new SecureRandom(), sessionClock);
    }

    SessionService(SessionRepository repository, SecureRandom random, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.random = Objects.requireNonNull(random, "random");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public IssuedSession issue(long userId) {
        if (userId <= 0) throw new IllegalArgumentException("userId must be positive");
        byte[] raw = new byte[TOKEN_BYTES];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant createdAt = clock.instant();
        Instant expiresAt = createdAt.plus(ABSOLUTE_TTL);
        repository.create(sha256(raw), userId, createdAt, expiresAt);
        return new IssuedSession(token, new AuthenticatedSession(userId, createdAt, expiresAt));
    }

    public Optional<AuthenticatedSession> authenticate(String token) {
        byte[] raw = decodeCanonical(token);
        if (raw == null) return Optional.empty();
        return repository.findActive(sha256(raw), clock.instant());
    }

    /** Revocation is idempotent; malformed tokens are ignored without a repository lookup. */
    public void revoke(String token) {
        byte[] raw = decodeCanonical(token);
        if (raw == null) return;
        repository.revoke(sha256(raw), clock.instant());
    }

    private static byte[] decodeCanonical(String token) {
        if (token == null || !token.matches(TOKEN_PATTERN)) return null;
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(token);
            if (decoded.length != TOKEN_BYTES
                    || !Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(token)) {
                return null;
            }
            return decoded;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static byte[] sha256(byte[] value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
            if (digest.length != DIGEST_BYTES) throw new IllegalStateException("unexpected SHA-256 length");
            return digest;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
