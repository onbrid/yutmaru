package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class TournamentChallengeTest {
    private static final Instant CREATED = Instant.parse("2026-12-04T00:00:00Z");
    private static final Instant EXPIRES = CREATED.plusSeconds(600);

    private TournamentChallenge pending() {
        return new TournamentChallenge("challenge-1", "tournament-1", "participant-a",
                "participant-b", CREATED, EXPIRES, null, null, TournamentChallenge.Status.PENDING);
    }

    @Test
    void acceptsOnlyByRecipientBeforeExpiryAndReturnsCopy() {
        TournamentChallenge original = pending();

        TournamentChallenge accepted = original.accept("participant-b", EXPIRES.minusNanos(1));

        assertEquals(TournamentChallenge.Status.ACCEPTED, accepted.status());
        assertEquals(EXPIRES.minusNanos(1), accepted.respondedAt());
        assertNull(accepted.gameId());
        assertNotSame(original, accepted);
        assertEquals(TournamentChallenge.Status.PENDING, original.status());
        assertThrows(IllegalStateException.class, () -> original.accept("participant-b", EXPIRES));
    }

    @Test
    void declinesOnlyByRecipient() {
        TournamentChallenge declined = pending().decline("participant-b", CREATED);
        assertEquals(TournamentChallenge.Status.DECLINED, declined.status());
        assertEquals(CREATED, declined.respondedAt());
        assertThrows(IllegalArgumentException.class, () -> pending().decline("participant-a", CREATED));
    }

    @Test
    void cancelsOnlyByRequester() {
        TournamentChallenge cancelled = pending().cancel("participant-a", CREATED);
        assertEquals(TournamentChallenge.Status.CANCELLED, cancelled.status());
        assertThrows(IllegalArgumentException.class, () -> pending().cancel("participant-b", CREATED));
    }

    @Test
    void expiresAtInclusiveBoundary() {
        assertThrows(IllegalStateException.class, () -> pending().expire(EXPIRES.minusNanos(1)));
        assertEquals(TournamentChallenge.Status.EXPIRED, pending().expire(EXPIRES).status());
        assertEquals(TournamentChallenge.Status.EXPIRED, pending().expire(EXPIRES.plusNanos(1)).status());
    }

    @Test
    void roundCloseCancelsPendingChallenge() {
        TournamentChallenge original = pending();
        TournamentChallenge cancelled = original.cancelByRoundClose(CREATED);
        assertEquals(TournamentChallenge.Status.CANCELLED_BY_ROUND_CLOSE, cancelled.status());
        assertNotSame(original, cancelled);
        assertEquals(cancelled, cancelled.cancelByRoundClose(CREATED));
    }

    @Test
    void rejectsRepeatedAndConflictingTerminalTransitions() {
        TournamentChallenge accepted = pending().accept("participant-b", CREATED);
        assertEquals(accepted, accepted.accept("participant-b", CREATED));
        assertThrows(IllegalStateException.class, () -> accepted.decline("participant-b", CREATED));
        assertThrows(IllegalStateException.class, () -> accepted.cancel("participant-a", CREATED));
        assertThrows(IllegalStateException.class, () -> accepted.expire(EXPIRES));
        assertThrows(IllegalStateException.class, () -> accepted.cancelByRoundClose(CREATED));

        TournamentChallenge expired = pending().expire(EXPIRES);
        assertEquals(expired, expired.expire(EXPIRES));
        assertEquals(expired, expired.expire(EXPIRES.minusNanos(1)));
        assertThrows(IllegalStateException.class, () -> expired.accept("participant-b", CREATED));
    }

    @Test
    void declineOrCancelAfterExpiryBecomesExpiredAndRepeatedTerminalCommandsAreIdempotent() {
        TournamentChallenge original = pending();
        TournamentChallenge declinedAfterExpiry = original.decline("participant-b", EXPIRES);
        assertEquals(TournamentChallenge.Status.EXPIRED, declinedAfterExpiry.status());
        assertEquals(declinedAfterExpiry, declinedAfterExpiry.decline("participant-b", EXPIRES.plusSeconds(1)));
        assertEquals(declinedAfterExpiry, declinedAfterExpiry.expire(EXPIRES));
        TournamentChallenge cancelledAfterExpiry = original.cancel("participant-a", EXPIRES);
        assertEquals(TournamentChallenge.Status.EXPIRED, cancelledAfterExpiry.status());
        assertEquals(cancelledAfterExpiry, cancelledAfterExpiry.cancel("participant-a", EXPIRES.plusSeconds(1)));
        TournamentChallenge expiredByClose = original.cancelByRoundClose(EXPIRES);
        assertEquals(TournamentChallenge.Status.EXPIRED, expiredByClose.status());
        assertEquals(expiredByClose, expiredByClose.cancelByRoundClose(EXPIRES.plusSeconds(1)));
    }

    @Test
    void rejectsInvalidIdsParticipantsAndTimes() {
        assertThrows(IllegalArgumentException.class, () -> new TournamentChallenge(
                " ", "tournament-1", "participant-a", "participant-b", CREATED, EXPIRES, null, null,
                TournamentChallenge.Status.PENDING));
        assertThrows(IllegalArgumentException.class, () -> new TournamentChallenge(
                "challenge-1", "tournament-1", "participant-a", "participant-a", CREATED, EXPIRES, null, null,
                TournamentChallenge.Status.PENDING));
        assertThrows(IllegalArgumentException.class, () -> new TournamentChallenge(
                "challenge-1", "tournament-1", "participant-a", "participant-b", CREATED, CREATED, null, null,
                TournamentChallenge.Status.PENDING));
        assertThrows(IllegalArgumentException.class, () -> pending().accept("wrong-participant", CREATED));
        assertThrows(IllegalArgumentException.class, () -> pending().decline(" ", CREATED));
        assertThrows(IllegalArgumentException.class, () -> pending().cancel("wrong-participant", CREATED));
    }

    @Test
    void lifecyclePreservesRequiredResponseAndRealGameAssociation() {
        TournamentChallenge accepted = pending().accept("participant-b", CREATED.plusSeconds(10));
        assertThrows(IllegalArgumentException.class, () -> accepted.activate(0));
        TournamentChallenge active = accepted.activate(987L);
        assertEquals(TournamentChallenge.Status.ACTIVE, active.status());
        assertEquals(CREATED.plusSeconds(10), active.respondedAt());
        assertEquals(987L, active.gameId());
        TournamentChallenge completed = active.complete();
        assertEquals(TournamentChallenge.Status.COMPLETED, completed.status());
        assertEquals(active.gameId(), completed.gameId());
        assertEquals(active.respondedAt(), completed.respondedAt());
        assertEquals(completed, completed.complete());
        assertThrows(IllegalStateException.class, () -> pending().complete());
    }

    @Test
    void statusShapeMatchesV4RequiredAndNullFields() {
        assertNull(pending().respondedAt());
        assertNull(pending().gameId());
        assertNull(pending().expire(EXPIRES).respondedAt());
        assertNull(pending().cancel("participant-a", CREATED).gameId());
        assertThrows(IllegalArgumentException.class, () -> new TournamentChallenge("c", "t", "a", "b",
                CREATED, EXPIRES, null, null, TournamentChallenge.Status.ACCEPTED));
        assertThrows(IllegalArgumentException.class, () -> new TournamentChallenge("c", "t", "a", "b",
                CREATED, EXPIRES, CREATED, null, TournamentChallenge.Status.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> new TournamentChallenge("c", "t", "a", "b",
                CREATED, EXPIRES, CREATED, 17L, TournamentChallenge.Status.DECLINED));
    }
}
