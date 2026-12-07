package com.onbrid.yutmaru.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SessionServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-28T03:00:00Z");

    @Test
    void issuesCanonical256BitTokenAndPersistsOnlySha256DigestWithFixedSevenDayExpiry() throws Exception {
        CapturingRepository repository = new CapturingRepository();
        SessionService service = new SessionService(repository, new java.security.SecureRandom(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        IssuedSession issued = service.issue(42);

        assertTrue(issued.token().matches("[A-Za-z0-9_-]{43}"));
        byte[] decoded = java.util.Base64.getUrlDecoder().decode(issued.token());
        assertEquals(32, decoded.length);
        assertTrue(Arrays.equals(MessageDigest.getInstance("SHA-256").digest(decoded), repository.digest));
        assertNotEquals(Arrays.toString(decoded), Arrays.toString(repository.digest));
        assertEquals(42, repository.userId);
        assertEquals(NOW, repository.createdAt);
        assertEquals(NOW.plusSeconds(7 * 24 * 60 * 60), repository.expiresAt);
        assertFalse(issued.toString().contains(issued.token()));
        assertEquals(Optional.of(issued.session()), service.authenticate(issued.token()));
    }

    @Test
    void rejectsMalformedOrNonCanonicalTokensBeforeRepositoryLookup() {
        CapturingRepository repository = new CapturingRepository();
        SessionService service = new SessionService(repository, new java.security.SecureRandom(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        String valid = service.issue(7).token();
        int reads = repository.reads;

        assertTrue(service.authenticate(null).isEmpty());
        assertTrue(service.authenticate(" ").isEmpty());
        assertTrue(service.authenticate(valid + "=").isEmpty());
        assertTrue(service.authenticate("+" + valid.substring(1)).isEmpty());
        assertEquals(reads, repository.reads);

        String otherCanonicalToken = (valid.charAt(0) == 'A' ? "B" : "A") + valid.substring(1);
        assertTrue(otherCanonicalToken.matches("[A-Za-z0-9_-]{43}"));
        assertTrue(service.authenticate(otherCanonicalToken).isEmpty());
        assertEquals(reads + 1, repository.reads);
    }

    @Test
    void expiryBoundaryIsExclusiveAndRevokeIsIdempotent() {
        CapturingRepository repository = new CapturingRepository();
        MutableClock clock = new MutableClock(NOW);
        SessionService service = new SessionService(repository, new java.security.SecureRandom(), clock);
        IssuedSession issued = service.issue(19);

        clock.instant = issued.session().expiresAt().minusNanos(1);
        assertTrue(service.authenticate(issued.token()).isPresent());
        clock.instant = issued.session().expiresAt();
        assertTrue(service.authenticate(issued.token()).isEmpty());
        assertEquals(issued.session().expiresAt(), repository.expiresAt);

        service.revoke(issued.token());
        service.revoke(issued.token());
        assertEquals(1, repository.revokeCalls);
        assertTrue(service.authenticate(issued.token()).isEmpty());
    }

    private static final class CapturingRepository implements SessionRepository {
        private byte[] digest;
        private long userId;
        private Instant createdAt;
        private Instant expiresAt;
        private Instant revokedAt;
        private int reads;
        private int revokeCalls;

        @Override public void create(byte[] tokenDigest, long userId, Instant createdAt, Instant expiresAt) {
            this.digest = Arrays.copyOf(tokenDigest, tokenDigest.length);
            this.userId = userId;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        @Override public Optional<AuthenticatedSession> findActive(byte[] tokenDigest, Instant now) {
            reads++;
            if (digest == null || !Arrays.equals(digest, tokenDigest) || revokedAt != null || !expiresAt.isAfter(now)) {
                return Optional.empty();
            }
            return Optional.of(new AuthenticatedSession(userId, createdAt, expiresAt));
        }

        @Override public void revoke(byte[] tokenDigest, Instant revokedAt) {
            if (digest != null && Arrays.equals(digest, tokenDigest) && this.revokedAt == null) {
                this.revokedAt = revokedAt;
                revokeCalls++;
            }
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private MutableClock(Instant instant) { this.instant = instant; }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
