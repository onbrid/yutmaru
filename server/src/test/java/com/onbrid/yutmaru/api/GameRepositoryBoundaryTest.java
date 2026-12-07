package com.onbrid.yutmaru.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.onbrid.yutmaru.api.GameModels.CreateGameRequest;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.MoveRequest;
import com.onbrid.yutmaru.api.GameModels.TeamInput;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.InMemoryGameRepository;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class GameRepositoryBoundaryTest {
    private static final String TEST_DEVICE_ID = "00000000-0000-0000-0000-000000000002";

    @Test
    void inMemoryRepositoryStoresAndFindsGameById() {
        InMemoryGameRepository repository = new InMemoryGameRepository();
        GameState game = new GameState();
        game.id = "game-1";

        assertSame(game, repository.save(game));
        assertSame(game, repository.findById("game-1"));
    }

    @Test
    void serviceSavesCreateAndSuccessfulStateChangingCommands() {
        CountingRepository repository = new CountingRepository();
        AtomicInteger stick = new AtomicInteger();
        GameService service = new GameService(repository, () -> stick.getAndIncrement() == 0);
        String deviceId = TEST_DEVICE_ID;
        GameState game = service.create(new CreateGameRequest(
            List.of(new TeamInput("Blue", List.of("Min")), new TeamInput("Red", List.of("Hong"))),
            2, false, null, null), deviceId);
        assertEquals(1, repository.saveCount);
        assertEquals(game.id, repository.findById(game.id).id);

        service.commandRoll(game.id, deviceId, null);
        assertEquals(2, repository.saveCount);
        GameState stored = repository.findById(game.id);
        assertNotNull(stored.pendingResults.get(0));

        service.commandSelect(game.id, deviceId, stored.pendingResults.get(0).result().name(), null);
        assertEquals(3, repository.saveCount);

        stored = repository.findById(game.id);
        int destination = stored.selectedResult.steps();
        service.commandMove(game.id, deviceId, new MoveRequest("T1-P1", destination), null);
        assertEquals(4, repository.saveCount);
        GameState moved = repository.findById(game.id);
        assertEquals(destination, moved.teams.get(0).pieces.get(0).position);
        assertEquals(List.of("THROW", "SELECT", "MOVE"), repository.commandTypes);
        assertEquals(3, repository.commandIds.size());
        assertEquals(3, repository.commandIds.stream().distinct().count(), "headerless commands get unique internal IDs");
    }

    private static final class CountingRepository implements GameRepository {
        private final InMemoryGameRepository delegate = new InMemoryGameRepository();
        private int saveCount;
        private final List<String> commandTypes = new ArrayList<>();
        private final List<String> commandIds = new ArrayList<>();

        @Override public GameState findById(String id) { return delegate.findById(id); }

        @Override public TournamentGame findTournamentGameByChallengeId(UUID challengeId) {
            return delegate.findTournamentGameByChallengeId(challengeId);
        }

        @Override public TournamentGameIdentity findTournamentGameIdentityByPublicId(String publicGameId) {
            return delegate.findTournamentGameIdentityByPublicId(publicGameId);
        }

        @Override public TournamentGameIdentity findTournamentGameIdentityByPersistedId(long persistedGameId) {
            return delegate.findTournamentGameIdentityByPersistedId(persistedGameId);
        }

        @Override public TournamentBracketGameIdentity findTournamentBracketGameIdentityByPublicId(String publicGameId) {
            return delegate.findTournamentBracketGameIdentityByPublicId(publicGameId);
        }

        @Override public TournamentGameSnapshot findFinishedTournamentGameSnapshot(UUID challengeId,
                String publicGameId) {
            return delegate.findFinishedTournamentGameSnapshot(challengeId, publicGameId);
        }

        @Override public TournamentGame createOrGetTournamentGame(UUID challengeId, GameState requestedGame) {
            return delegate.createOrGetTournamentGame(challengeId, requestedGame);
        }

        @Override public GameState mutateTournamentGame(UUID challengeId, String publicGameId,
                java.util.function.UnaryOperator<GameState> mutation) {
            return delegate.mutateTournamentGame(challengeId, publicGameId, mutation);
        }

        @Override public GameState save(GameState game) {
            saveCount++;
            return delegate.save(game);
        }

        @Override public Object executeCommand(String gameId, byte[] commandId, byte[] requestHash,
                long expectedVersion, String commandType, String normalizedInput, Supplier<Object> action) {
            commandTypes.add(commandType);
            commandIds.add(new String(commandId, java.nio.charset.StandardCharsets.US_ASCII));
            return delegate.executeCommand(gameId, commandId, requestHash, expectedVersion, commandType, normalizedInput, action);
        }
    }
}
