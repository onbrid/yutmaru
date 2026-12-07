package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class InMemoryTournamentRepositoryScopeTest {
    private static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");

    @Test
    void rejectsTournamentFromAnotherScopeWithoutChangingEitherStoredTournament() {
        InMemoryTournamentRepository repository = new InMemoryTournamentRepository();
        String transactionTournamentId = UUID.randomUUID().toString();
        String otherTournamentId = UUID.randomUUID().toString();
        Tournament original = tournament(transactionTournamentId, "Original");
        Tournament other = tournament(otherTournamentId, "Other");

        repository.transact(transactionTournamentId, tx -> {
            tx.saveTournament(original);
            return null;
        });
        repository.transact(otherTournamentId, tx -> {
            tx.saveTournament(other);
            return null;
        });

        assertThrows(IllegalArgumentException.class, () -> repository.transact(transactionTournamentId, tx -> {
            tx.saveTournament(other.withState(TournamentStatus.CANCELLED, true));
            return null;
        }));

        repository.transact(transactionTournamentId, tx -> {
            assertEquals(original, tx.tournament().orElseThrow());
            return null;
        });
        repository.transact(otherTournamentId, tx -> {
            assertEquals(other, tx.tournament().orElseThrow());
            return null;
        });
    }

    private static Tournament tournament(String id, String title) {
        return new Tournament(id, title, 8, ApprovalMode.IMMEDIATE, TournamentStatus.RECRUITING,
                false, "manager-hash", NOW, 0, TournamentRules.defaults());
    }
}
