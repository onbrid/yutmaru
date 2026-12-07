package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RoundOneProgressTest {
    private static final Instant DEADLINE = Instant.parse("2026-12-04T12:00:00Z");
    private static final Set<String> PLAYERS = Set.of("A", "B", "C", "D");

    @Test
    void validatesTargetAgainstConfirmedParticipantsAndRequiresDeadline() {
        assertThrows(IllegalArgumentException.class, () -> new RoundOneProgress(0, PLAYERS, DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> new RoundOneProgress(5, PLAYERS, DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> new RoundOneProgress(1, Set.of(), DEADLINE));
        assertThrows(NullPointerException.class, () -> new RoundOneProgress(1, PLAYERS, null));
        assertThrows(IllegalArgumentException.class, () -> new RoundOneProgress(1, Set.of("A", " "), DEADLINE));
        assertEquals(1, new RoundOneProgress(1, PLAYERS, DEADLINE).advancementTarget());
        assertEquals(4, new RoundOneProgress(4, PLAYERS, DEADLINE).confirmedParticipantCount());
    }

    @Test
    void winnerGetsOneWinLoserKeepsScoreAndThreeWinsQualify() {
        RoundOneProgress progress = new RoundOneProgress(2, PLAYERS, DEADLINE).start();
        progress = win(progress, "m1", "A", "B");
        progress = win(progress, "m2", "A", "C");
        assertEquals(2, progress.winsFor("A"));
        assertEquals(0, progress.winsFor("B"));
        assertEquals(RoundOneProgress.ParticipantStatus.WAITING, progress.standingFor("A").status());
        assertEquals(RoundOneProgress.Status.ACTIVE, progress.status());
        assertTrue(progress.acceptsNewChallenges());

        progress = win(progress, "m3", "A", "D");
        assertEquals(3, progress.winsFor("A"));
        assertEquals(RoundOneProgress.ParticipantStatus.QUALIFIED, progress.standingFor("A").status());
        assertEquals(1, progress.qualifiedCount());
        assertEquals(RoundOneProgress.Status.ACTIVE, progress.status());
        assertTrue(progress.acceptsNewChallenges());
        RoundOneProgress afterQualification = progress;
        assertThrows(IllegalStateException.class, () -> afterQualification.approveMatch("m4", "A", "B"));
    }

    @Test
    void targetReachedClosesNewChallengesButDrainsEveryPreviouslyApprovedMatch() {
        RoundOneProgress progress = new RoundOneProgress(1, PLAYERS, DEADLINE).start();
        progress = win(progress, "m-pre-a1", "A", "B");
        progress = win(progress, "m-pre-a2", "A", "B");
        progress = win(progress, "m-pre-c1", "C", "D");
        progress = win(progress, "m-pre-c2", "C", "D");
        progress = progress.approveMatch("m1", "A", "B");
        progress = progress.approveMatch("m2", "C", "D");
        progress = progress.recordResult("m1", "A", "B");

        assertEquals(RoundOneProgress.Status.CLOSING, progress.status());
        assertFalse(progress.acceptsNewChallenges());
        assertEquals(1, progress.activeMatchCount());
        RoundOneProgress beforeDrain = progress;
        assertThrows(IllegalStateException.class, beforeDrain::finishClosing);

        progress = progress.recordResult("m2", "C", "D");
        assertEquals(2, progress.qualifiedCount());
        assertEquals(3, progress.winsFor("C"));
        assertEquals(RoundOneProgress.Status.CLOSING, progress.status());
        assertFalse(progress.acceptsNewChallenges());
        assertEquals(RoundOneProgress.Status.CLOSED, progress.finishClosing().status());
    }

    @Test
    void repeatedResultIsIdempotentAndConflictingReplayIsRejected() {
        RoundOneProgress active = new RoundOneProgress(2, PLAYERS, DEADLINE).start()
                .approveMatch("m1", "A", "B");
        RoundOneProgress first = active.recordResult("m1", "A", "B");
        assertSame(first, first.recordResult("m1", "A", "B"));
        assertEquals(1, first.winsFor("A"));
        assertThrows(IllegalArgumentException.class, () -> first.recordResult("m1", "B", "A"));
    }

    @Test
    void onlyConfirmedParticipantsCanEnterMatchesOrReceiveResults() {
        RoundOneProgress active = new RoundOneProgress(1, PLAYERS, DEADLINE).start();
        assertFalse(active.isParticipant("outsider"));
        assertThrows(IllegalArgumentException.class, () -> active.approveMatch("m1", "A", "outsider"));
        assertThrows(IllegalArgumentException.class, () -> active.recordResult("m1", "outsider", "A"));
        assertThrows(IllegalArgumentException.class, () -> active.approveMatch("m1", "A", "A"));
    }

    @Test
    void onlyOneActiveMatchPerParticipantAndSnapshotsAreImmutable() {
        RoundOneProgress initial = new RoundOneProgress(2, PLAYERS, DEADLINE);
        RoundOneProgress active = initial.start().approveMatch("m1", "A", "B");
        assertThrows(IllegalStateException.class, () -> active.approveMatch("m2", "B", "C"));
        assertThrows(IllegalStateException.class, () -> active.approveMatch("m2", "A", "C"));
        RoundOneProgress afterResult = active.recordResult("m1", "A", "B");
        assertEquals(RoundOneProgress.Status.READY, initial.status());
        assertEquals(0, initial.winsFor("A"));
        assertEquals(1, afterResult.winsFor("A"));
        assertThrows(UnsupportedOperationException.class, () -> afterResult.winsByParticipant().put("X", 1));
    }

    @Test
    void forceCloseIsOnlyAvailableAfterDeadlineAndDrainsApprovedMatch() {
        RoundOneProgress active = new RoundOneProgress(2, PLAYERS, DEADLINE).start()
                .approveMatch("m1", "A", "B");
        assertThrows(IllegalStateException.class, () -> active.forceClose(DEADLINE.minusNanos(1)));
        RoundOneProgress closing = active.forceClose(DEADLINE);
        RoundOneProgress forcedClosing = closing;
        assertEquals(RoundOneProgress.Status.CLOSING, closing.status());
        assertFalse(closing.acceptsNewChallenges());
        assertThrows(IllegalStateException.class, () -> forcedClosing.approveMatch("m2", "C", "D"));
        assertThrows(IllegalStateException.class, closing::finishClosing);
        closing = closing.recordResult("m1", "A", "B");
        assertEquals(RoundOneProgress.Status.CLOSED, closing.finishClosing().status());
        assertFalse(closing.finishClosing().acceptsNewChallenges());
        RoundOneProgress finalClosing = closing;
        assertSame(finalClosing, finalClosing.recordResult("m1", "A", "B"));
    }

    @Test
    void rejectsInvalidResultsAndInvalidStateTransitions() {
        RoundOneProgress ready = new RoundOneProgress(2, PLAYERS, DEADLINE);
        assertThrows(IllegalStateException.class, () -> ready.recordResult("m1", "A", "B"));
        assertThrows(IllegalStateException.class, () -> ready.forceClose(DEADLINE));
        assertThrows(IllegalStateException.class, ready::finishClosing);
        RoundOneProgress active = ready.start().approveMatch("m1", "A", "B");
        assertThrows(IllegalArgumentException.class, () -> active.recordResult("m1", "A", "A"));
        assertThrows(IllegalArgumentException.class, () -> active.recordResult("unknown", "A", "B"));
        assertThrows(IllegalArgumentException.class, () -> active.recordResult("m1", "C", "D"));
        assertThrows(NullPointerException.class, () -> active.approveMatch(null, "A", "B"));
        assertThrows(IllegalStateException.class, () -> ready.start().start());
    }

    private static RoundOneProgress win(RoundOneProgress progress, String matchId, String winner, String loser) {
        return progress.approveMatch(matchId, winner, loser).recordResult(matchId, winner, loser);
    }
}
