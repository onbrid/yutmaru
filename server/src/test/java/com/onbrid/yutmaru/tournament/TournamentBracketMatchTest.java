package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TournamentBracketMatchTest {
    @Test void supportsByeAndCompletedServerSnapshotAsImmutableValues() {
        String tournament = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        Instant now = Instant.parse("2026-12-04T00:00:00Z");

        var bye = new TournamentBracketMatch(UUID.randomUUID().toString(), tournament, 2, 1,
                first, null, TournamentBracketMatch.Status.BYE, first, null,
                null, null, null, null, null, now, 0);
        assertTrue(bye.containsParticipant(first));
        assertThrows(IllegalArgumentException.class, () -> new TournamentBracketMatch(UUID.randomUUID().toString(),
                tournament, 2, 3, first, second, TournamentBracketMatch.Status.BYE, first, null,
                null, null, null, null, null, now, 0));

        var completed = new TournamentBracketMatch(UUID.randomUUID().toString(), tournament, 2, 2,
                first, second, TournamentBracketMatch.Status.COMPLETED, second, first,
                UUID.randomUUID().toString(), 10L, 4L, now, now, now, 1);
        assertTrue(completed.containsParticipant(completed.winnerRegistrationId()));
    }

    @Test void rejectsRoundOneAndDuplicateParticipantSlots() {
        String tournament = UUID.randomUUID().toString();
        String participant = UUID.randomUUID().toString();
        Instant now = Instant.now();
        assertThrows(IllegalArgumentException.class, () -> new TournamentBracketMatch(UUID.randomUUID().toString(),
                tournament, 1, 1, participant, UUID.randomUUID().toString(), TournamentBracketMatch.Status.SCHEDULED,
                null, null, null, null, null, null, null, now, 0));
        assertThrows(IllegalArgumentException.class, () -> new TournamentBracketMatch(UUID.randomUUID().toString(),
                tournament, 2, 1, participant, participant, TournamentBracketMatch.Status.SCHEDULED,
                null, null, null, null, null, null, null, now, 0));
    }

    @Test void activeAndCompletedStatesRequireAuthoritativeServerGameData() {
        String tournament = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        Instant now = Instant.now();
        assertThrows(IllegalArgumentException.class, () -> new TournamentBracketMatch(UUID.randomUUID().toString(),
                tournament, 2, 1, first, second, TournamentBracketMatch.Status.ACTIVE,
                null, null, null, null, null, null, null, now, 0));
        assertThrows(IllegalArgumentException.class, () -> new TournamentBracketMatch(UUID.randomUUID().toString(),
                tournament, 2, 1, first, second, TournamentBracketMatch.Status.COMPLETED,
                first, second, null, null, null, null, null, now, 0));
    }
}
