package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.Team;
import java.util.ArrayList;
import java.util.UUID;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TournamentGameIdentityTest {
    @Test
    void challengeRetryReturnsTheOriginalPublicAndPersistedIds() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID challengeId = UUID.randomUUID();
        GameState first = game(UUID.randomUUID());
        GameState retry = game(UUID.randomUUID());

        GameRepository.TournamentGame created = repository.createOrGetTournamentGame(challengeId, first);
        GameRepository.TournamentGame replayed = repository.createOrGetTournamentGame(challengeId, retry);

        assertEquals(first.id, created.identity().publicGameId());
        assertEquals(created.identity(), replayed.identity());
        assertEquals(first.id, replayed.game().id);
        assertEquals(created.identity(), repository.findTournamentGameIdentityByPublicId(first.id));
        assertEquals(created.identity(), repository.findTournamentGameIdentityByPersistedId(
                created.identity().persistedGameId()));
    }

    @Test
    void anotherChallengeCannotClaimAnExistingPublicUuid() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        GameState game = game(UUID.randomUUID());
        repository.createOrGetTournamentGame(UUID.randomUUID(), game);

        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentGame(UUID.randomUUID(), game(UUID.fromString(game.id))));
    }

    @Test
    void finishedSnapshotUsesPersistedVersionAndServerEndTimeWithoutExposingMutableStoredState() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID challengeId = UUID.randomUUID();
        GameState game = game(UUID.randomUUID());
        Team team = new Team();
        team.id = "T1";
        team.name = "Blue";
        team.participants = new ArrayList<>(java.util.List.of("Player"));
        Piece piece = new Piece("T1-1");
        piece.trail.add(3);
        team.pieces.add(piece);
        game.teams.add(team);
        repository.createOrGetTournamentGame(challengeId, game);
        assertSnapshotFailure(GameRepository.TournamentGameSnapshotFailure.GAME_NOT_FINISHED,
                () -> repository.findFinishedTournamentGameSnapshot(challengeId, game.id));

        game.status = "FINISHED";
        game.version = 8;
        repository.save(game);
        GameRepository.TournamentGameSnapshot snapshot =
                repository.findFinishedTournamentGameSnapshot(challengeId, game.id);

        assertEquals(8, snapshot.persistedVersion());
        assertEquals(8, snapshot.game().version);
        assertEquals("FINISHED", snapshot.game().status);
        assertTrue(snapshot.endedAt().isBefore(Instant.now().plusSeconds(1)));
        assertNotSame(game, snapshot.game());
        snapshot.game().status = "PLAYING";
        snapshot.game().teams.get(0).rank = 99;
        snapshot.game().teams.get(0).participants.set(0, "Mutated");
        snapshot.game().teams.get(0).pieces.get(0).position = 12;
        snapshot.game().teams.get(0).pieces.get(0).trail.add(7);
        assertEquals("FINISHED", repository.findById(game.id).status,
                "snapshot callers must not mutate the stored game state");
        GameState reread = repository.findById(game.id);
        assertEquals(0, reread.teams.get(0).rank);
        assertEquals("Player", reread.teams.get(0).participants.get(0));
        assertEquals(-1, reread.teams.get(0).pieces.get(0).position);
        assertEquals(java.util.List.of(3), reread.teams.get(0).pieces.get(0).trail);
    }

    @Test
    void finishedSnapshotRejectsWrongChallengeAndDetectsUnsavedVersionMutation() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        UUID challengeId = UUID.randomUUID();
        GameState game = game(UUID.randomUUID());
        repository.createOrGetTournamentGame(challengeId, game);
        game.status = "FINISHED";
        game.version = 3;
        repository.save(game);

        assertSnapshotFailure(GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                () -> repository.findFinishedTournamentGameSnapshot(UUID.randomUUID(), game.id));
        game.version = 4;
        assertSnapshotFailure(GameRepository.TournamentGameSnapshotFailure.VERSION_MISMATCH,
                () -> repository.findFinishedTournamentGameSnapshot(challengeId, game.id));
    }

    private static void assertSnapshotFailure(GameRepository.TournamentGameSnapshotFailure expected,
            Runnable action) {
        var error = assertThrows(GameRepository.TournamentGameSnapshotException.class, action::run);
        assertEquals(expected, error.failure());
    }

    private static GameState game(UUID id) {
        GameState game = new GameState();
        game.id = id.toString();
        return game;
    }
}
