package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.onbrid.yutmaru.api.GameModels.GameState;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class InMemoryGameRepositoryTest {
    @Test
    void finishedBracketSnapshotValidatesIdentityAndReturnsDefensiveCopyWithPersistedMetadata() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());
        com.onbrid.yutmaru.api.GameModels.Team team = new com.onbrid.yutmaru.api.GameModels.Team();
        team.name = "청팀";
        com.onbrid.yutmaru.api.GameModels.Piece piece = new com.onbrid.yutmaru.api.GameModels.Piece("piece-1");
        piece.position = 4;
        piece.trail.add(2);
        team.pieces.add(piece);
        requested.teams.add(team);
        GameRepository.TournamentBracketGame created = repository.createOrGetTournamentBracketGame(matchId, requested);
        repository.mutateTournamentBracketGame(matchId, requested.id, current -> {
            current.version++;
            current.status = "FINISHED";
            return current;
        });

        GameRepository.TournamentBracketGameSnapshot snapshot =
                repository.findFinishedTournamentBracketGameSnapshot(matchId, requested.id);

        assertEquals(created.identity(), snapshot.identity());
        assertEquals("FINISHED", snapshot.game().status);
        assertEquals(snapshot.game().version, snapshot.persistedVersion());
        assertNotNull(snapshot.endedAt());
        snapshot.game().status = "PLAYING";
        snapshot.game().teams.get(0).name = "변경된 팀";
        snapshot.game().teams.get(0).pieces.get(0).position = 20;
        snapshot.game().teams.get(0).pieces.get(0).trail.add(20);
        assertEquals("FINISHED", snapshot.game().status);
        GameState reloaded = repository.findFinishedTournamentBracketGameSnapshot(matchId, requested.id).game();
        assertEquals("청팀", reloaded.teams.get(0).name);
        assertEquals(4, reloaded.teams.get(0).pieces.get(0).position);
        assertEquals(java.util.List.of(2), reloaded.teams.get(0).pieces.get(0).trail);
    }

    @Test
    void finishedBracketSnapshotRejectsStoredGameIdThatDiffersFromPublicUuid() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());
        repository.createOrGetTournamentBracketGame(matchId, requested);
        repository.mutateTournamentBracketGame(matchId, requested.id, current -> {
            current.version++;
            current.status = "FINISHED";
            return current;
        });
        repository.findById(requested.id).id = UUID.randomUUID().toString();

        assertSnapshotFailure(repository, matchId, requested.id,
                GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH);
    }

    @Test
    void finishedBracketSnapshotRejectsIdentityStatusEndTimeAndVersionFailures() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());
        repository.createOrGetTournamentBracketGame(matchId, requested);

        assertSnapshotFailure(repository, UUID.randomUUID(), requested.id,
                GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH);
        assertSnapshotFailure(repository, matchId, UUID.randomUUID().toString(),
                GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH);
        assertSnapshotFailure(repository, matchId, requested.id,
                GameRepository.TournamentGameSnapshotFailure.GAME_NOT_FINISHED);
        assertThrows(IllegalArgumentException.class,
                () -> repository.findFinishedTournamentBracketGameSnapshot(null, requested.id));
        assertThrows(IllegalArgumentException.class,
                () -> repository.findFinishedTournamentBracketGameSnapshot(matchId, null));

        // Simulate persisted terminal JSON without the corresponding server ended_at metadata.
        repository.findById(requested.id).status = "FINISHED";
        assertSnapshotFailure(repository, matchId, requested.id,
                GameRepository.TournamentGameSnapshotFailure.MISSING_ENDED_AT);

        InMemoryGameRepository versionRepository = new InMemoryGameRepository();
        UUID versionMatchId = UUID.randomUUID();
        GameState versionGame = game(UUID.randomUUID());
        versionRepository.createOrGetTournamentBracketGame(versionMatchId, versionGame);
        versionRepository.mutateTournamentBracketGame(versionMatchId, versionGame.id, current -> {
            current.version++;
            current.status = "FINISHED";
            return current;
        });
        versionRepository.findById(versionGame.id).version++;
        assertSnapshotFailure(versionRepository, versionMatchId, versionGame.id,
                GameRepository.TournamentGameSnapshotFailure.VERSION_MISMATCH);
    }

    @Test
    void bracketIdentityLookupsAndRetryUsePersistedInitialSnapshotAfterGameMutation() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());

        GameRepository.TournamentBracketGame created = repository.createOrGetTournamentBracketGame(matchId, requested);
        GameState updated = repository.mutateTournamentBracketGame(matchId, requested.id, latest -> {
            latest.version++;
            latest.status = "ACTIVE";
            return latest;
        });
        GameRepository.TournamentBracketGame retried = repository.createOrGetTournamentBracketGame(matchId, requested);

        assertEquals(created.identity(), retried.identity());
        assertEquals(updated.version, retried.game().version);
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByMatchId(matchId));
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByPublicId(requested.id));
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByPersistedId(
                created.identity().persistedGameId()));
        assertNotNull(repository.findById(requested.id));
    }

    @Test
    void bracketCreationRejectsConflictingPublicIdsAndInitialSnapshotsWithoutPartialRows() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());
        GameRepository.TournamentBracketGame created = repository.createOrGetTournamentBracketGame(matchId, requested);

        GameState differentPublicId = game(UUID.randomUUID());
        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentBracketGame(matchId, differentPublicId));
        GameState differentSnapshot = game(UUID.fromString(requested.id));
        differentSnapshot.activeParticipant = "Changed request";
        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentBracketGame(matchId, differentSnapshot));
        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentBracketGame(UUID.randomUUID(), requested));

        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByMatchId(matchId));
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByPublicId(requested.id));
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByPersistedId(
                created.identity().persistedGameId()));
    }

    @Test
    void bracketCreationRejectsPublicIdOwnedByRoundOneAndPreservesItsGameAndIdentity() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID challengeId = UUID.randomUUID();
        GameState roundOneGame = game(UUID.randomUUID());
        roundOneGame.version = 7;
        roundOneGame.activeParticipant = "Round one player";
        GameRepository.TournamentGame roundOne = repository.createOrGetTournamentGame(challengeId, roundOneGame);
        UUID bracketMatchId = UUID.randomUUID();

        GameState bracketRequest = game(UUID.fromString(roundOneGame.id));
        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentBracketGame(bracketMatchId, bracketRequest));

        assertEquals(roundOne.identity(), repository.findTournamentGameIdentityByPublicId(roundOneGame.id));
        assertEquals(roundOne.identity(), repository.findTournamentGameIdentityByPersistedId(
                roundOne.identity().persistedGameId()));
        assertEquals(roundOneGame.version, repository.findById(roundOneGame.id).version);
        assertEquals(roundOneGame.activeParticipant, repository.findById(roundOneGame.id).activeParticipant);
        assertEquals(null, repository.findTournamentBracketGameIdentityByMatchId(bracketMatchId));
        assertEquals(null, repository.findTournamentBracketGameIdentityByPublicId(roundOneGame.id));
        assertEquals(null, repository.findTournamentBracketGameIdentityByPersistedId(
                roundOne.identity().persistedGameId()));
    }

    @Test
    void bracketMutationCallbackFailureDoesNotChangeStoredGame() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());
        requested.version = 3;
        GameRepository.TournamentBracketGame created = repository.createOrGetTournamentBracketGame(matchId, requested);

        assertThrows(IllegalStateException.class, () -> repository.mutateTournamentBracketGame(
                matchId, requested.id, latest -> {
                    latest.version++;
                    latest.status = "FINISHED";
                    latest.activeParticipant = "Mutation that must roll back";
                    throw new IllegalStateException("Injected callback failure");
                }));

        GameState stored = repository.findById(requested.id);
        assertEquals(requested.version, stored.version);
        assertEquals(requested.status, stored.status);
        assertEquals(requested.activeParticipant, stored.activeParticipant);
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByMatchId(matchId));
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByPublicId(requested.id));
        assertEquals(created.identity(), repository.findTournamentBracketGameIdentityByPersistedId(
                created.identity().persistedGameId()));
    }

    @Test
    void bracketMutationRequiresTheExactMatchAndPublicUuidPair() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID matchId = UUID.randomUUID();
        GameState requested = game(UUID.randomUUID());
        repository.createOrGetTournamentBracketGame(matchId, requested);

        assertThrows(NoSuchElementException.class, () -> repository.mutateTournamentBracketGame(
                UUID.randomUUID(), requested.id, current -> current));
        assertThrows(NoSuchElementException.class, () -> repository.mutateTournamentBracketGame(
                matchId, UUID.randomUUID().toString(), current -> current));
        GameState changed = repository.mutateTournamentBracketGame(matchId, requested.id, current -> {
            current.version++;
            return current;
        });
        assertEquals(1, changed.version);
    }

    private static GameState game(UUID publicId) {
        GameState game = new GameState();
        game.id = publicId.toString();
        game.status = "PLAYING";
        game.activeParticipant = "Player";
        return game;
    }

    private static void assertSnapshotFailure(InMemoryGameRepository repository, UUID matchId,
            String publicGameId, GameRepository.TournamentGameSnapshotFailure expected) {
        GameRepository.TournamentGameSnapshotException error = assertThrows(
                GameRepository.TournamentGameSnapshotException.class,
                () -> repository.findFinishedTournamentBracketGameSnapshot(matchId, publicGameId));
        assertEquals(expected, error.failure());
    }
}
