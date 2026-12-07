package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TournamentFinalStandingRepositoryTest {
    @Test void inMemoryStoresNullableRanksAndRoundOneEliminationFactsAndRollsBack() {
        var repository = new InMemoryTournamentRepository();
        String tournamentId = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        Instant now = Instant.parse("2026-12-05T00:00:00Z");
        seedMemory(repository, tournamentId, first, second, now);

        var unranked = new TournamentFinalStanding(tournamentId, first, null, 2, 1, null);
        var ranked = new TournamentFinalStanding(tournamentId, second, 1, 3, null, null);
        repository.transact(tournamentId, tx -> {
            tx.saveFinalStanding(unranked);
            tx.saveFinalStanding(ranked);
            return null;
        });

        assertEquals(unranked, repository.transact(tournamentId, tx -> tx.finalStanding(first).orElseThrow()));
        assertEquals(2, repository.transact(tournamentId, tx -> tx.finalStandings().size()).intValue());
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, first, 3,
                    TournamentRoundParticipant.Status.QUALIFIED, now, 1));
            tx.saveFinalStanding(new TournamentFinalStanding(tournamentId, first, 1, 3, null, null));
            throw new IllegalStateException("rollback");
        }));
        assertEquals(unranked, repository.transact(tournamentId, tx -> tx.finalStanding(first).orElseThrow()));
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, first, 3,
                    TournamentRoundParticipant.Status.QUALIFIED, now, 1));
            tx.saveFinalStanding(new TournamentFinalStanding(tournamentId, first, 1, 3, null, null));
            return null;
        }));
        assertThrows(IllegalArgumentException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveFinalStanding(new TournamentFinalStanding(tournamentId, second, null, 3, 1, null));
            return null;
        }));
        assertThrows(IllegalArgumentException.class,
                () -> new TournamentFinalStanding(tournamentId, first, 1, 2, 1, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TournamentFinalStanding(tournamentId, first, 5, 2, 1, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TournamentFinalStanding(tournamentId, first, null, 2, 2, null));
    }

    private static void seedMemory(InMemoryTournamentRepository repository, String tournamentId,
                                   String first, String second, Instant now) {
        repository.transact(tournamentId, tx -> {
            tx.saveTournament(new Tournament(tournamentId, "Standing", 4, ApprovalMode.IMMEDIATE,
                    TournamentStatus.REGISTRATION_CLOSED, true, "a".repeat(64), now, 0, TournamentRules.defaults()));
            tx.saveRegistration(registration(first, tournamentId, 1, now));
            tx.saveRegistration(registration(second, tournamentId, 2, now));
            tx.saveRound(new TournamentRound(tournamentId, 1, TournamentRound.Type.RANDOM_LEAGUE,
                    TournamentRound.Status.CLOSED, 2, null, now, now, 0));
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, first, 2,
                    TournamentRoundParticipant.Status.ELIMINATED, now, 0));
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, second, 3,
                    TournamentRoundParticipant.Status.QUALIFIED, now, 0));
            return null;
        });
    }

    private static TournamentRegistration registration(String id, String tournamentId, int number, Instant now) {
        return new TournamentRegistration(id, tournamentId, number, "P" + number, "b".repeat(64),
                RegistrationStatus.CONFIRMED, now, null, null);
    }
}
