package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class InMemoryTournamentBracketMatchRepositoryTest {
    @Test void savesReloadsAndRollsBackBracketMatchesAtomically() {
        var repository = new InMemoryTournamentRepository();
        String tournamentId = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        repository.transact(tournamentId, tx -> {
            tx.saveTournament(new Tournament(tournamentId, "Bracket", 4, ApprovalMode.IMMEDIATE,
                    TournamentStatus.REGISTRATION_CLOSED, true, "a".repeat(64), now, 0, TournamentRules.defaults()));
            tx.saveRegistration(registration(first, tournamentId, 1, now));
            tx.saveRegistration(registration(second, tournamentId, 2, now));
            tx.saveRound(new TournamentRound(tournamentId, 2, TournamentRound.Type.KNOCKOUT,
                    TournamentRound.Status.PLANNED, 2, null, null, null, 0));
            tx.saveRoundParticipant(participant(first, tournamentId, now));
            tx.saveRoundParticipant(participant(second, tournamentId, now));
            return null;
        });

        var match = new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId, 2, 1,
                first, second, TournamentBracketMatch.Status.SCHEDULED, null, null,
                null, null, null, null, null, now, 0);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(match); return null; });
        assertEquals(match, repository.transact(tournamentId, tx -> tx.bracketMatch(2, match.id()).orElseThrow()));
        assertEquals(java.util.List.of(match), repository.transact(tournamentId, tx -> tx.bracketMatches(2)));

        String rolledBackId = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveBracketMatch(new TournamentBracketMatch(rolledBackId, tournamentId, 2, 2,
                    first, null, TournamentBracketMatch.Status.BYE,
                    first, null, null, null, null, null, null, now, 0));
            throw new IllegalStateException("rollback");
        }));
        boolean absentAfterRollback = repository.transact(tournamentId, tx -> tx.bracketMatch(2, rolledBackId).isEmpty());
        assertTrue(absentAfterRollback);
    }

    private static TournamentRegistration registration(String id, String tournamentId, int number, Instant now) {
        return new TournamentRegistration(id, tournamentId, number, "P" + number, "b".repeat(64),
                RegistrationStatus.CONFIRMED, now, null, null);
    }

    private static TournamentRoundParticipant participant(String id, String tournamentId, Instant now) {
        return new TournamentRoundParticipant(tournamentId, 2, id, 0,
                TournamentRoundParticipant.Status.ADVANCED, now, 0);
    }
}
