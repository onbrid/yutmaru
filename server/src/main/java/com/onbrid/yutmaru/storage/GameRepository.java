package com.onbrid.yutmaru.storage;

import com.onbrid.yutmaru.api.GameModels.GameState;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.UnaryOperator;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Storage boundary for the current game state. */
public interface GameRepository {
    /** Stable identity for a tournament game: UUID is public; numeric ID is database-internal. */
    record TournamentGameIdentity(UUID challengeId, String publicGameId, long persistedGameId) {}
    record TournamentGame(TournamentGameIdentity identity, GameState game) {}

    /** Durable identity for a tournament bracket match, independent of Round-1 challenges. */
    record TournamentBracketGameIdentity(UUID bracketMatchId, String publicGameId, long persistedGameId) {}
    record TournamentBracketGame(TournamentBracketGameIdentity identity, GameState game) {}

    /** One authoritative, immutable-in-time read of a completed tournament game. */
    record TournamentGameSnapshot(TournamentGameIdentity identity, GameState game,
            long persistedVersion, Instant endedAt) {
        private static final ObjectMapper COPY_MAPPER = JsonMapper.builder().findAndAddModules().build();

        public TournamentGameSnapshot {
            game = copy(game);
        }

        @Override
        public GameState game() {
            return copy(game);
        }

        private static GameState copy(GameState source) {
            if (source == null) throw new IllegalArgumentException("game snapshot is required");
            try {
                return COPY_MAPPER.readValue(COPY_MAPPER.writeValueAsString(source), GameState.class);
            } catch (JacksonException error) {
                throw new IllegalStateException("Could not defensively copy tournament game snapshot", error);
            }
        }
    }

    /** One authoritative, immutable-in-time read of a completed bracket game. */
    record TournamentBracketGameSnapshot(TournamentBracketGameIdentity identity, GameState game,
            long persistedVersion, Instant endedAt) {
        private static final ObjectMapper COPY_MAPPER = JsonMapper.builder().findAndAddModules().build();

        public TournamentBracketGameSnapshot {
            game = copy(game);
        }

        @Override
        public GameState game() {
            return copy(game);
        }

        private static GameState copy(GameState source) {
            if (source == null) throw new IllegalArgumentException("game snapshot is required");
            try {
                return COPY_MAPPER.readValue(COPY_MAPPER.writeValueAsString(source), GameState.class);
            } catch (JacksonException error) {
                throw new IllegalStateException("Could not defensively copy tournament bracket game snapshot", error);
            }
        }
    }

    enum TournamentGameSnapshotFailure {
        IDENTITY_MISMATCH, GAME_NOT_FINISHED, STATUS_MISMATCH, MISSING_ENDED_AT, VERSION_MISMATCH
    }

    final class TournamentGameSnapshotException extends IllegalStateException {
        private final TournamentGameSnapshotFailure failure;

        public TournamentGameSnapshotException(TournamentGameSnapshotFailure failure, String message) {
            super(message);
            this.failure = failure;
        }

        public TournamentGameSnapshotFailure failure() { return failure; }
    }

    GameState findById(String id) throws NoSuchElementException;

    TournamentGame findTournamentGameByChallengeId(UUID challengeId);

    TournamentGameIdentity findTournamentGameIdentityByPublicId(String publicGameId);

    TournamentGameIdentity findTournamentGameIdentityByPersistedId(long persistedGameId);

    /**
     * Reads a tournament game's latest completed state and its durable metadata atomically.
     * Missing/mismatched challenge, public UUID, or persisted game ID fails with IDENTITY_MISMATCH;
     * non-FINISHED state, missing server end time, and JSON/row version disagreement have distinct failures.
     */
    TournamentGameSnapshot findFinishedTournamentGameSnapshot(UUID challengeId, String publicGameId);

    /**
     * Reads a bracket game's latest completed state and durable metadata atomically.
     * A mismatched match/public UUID pair fails with IDENTITY_MISMATCH; non-FINISHED state,
     * missing server end time, and JSON/row version disagreement use their corresponding failures.
     */
    default TournamentBracketGameSnapshot findFinishedTournamentBracketGameSnapshot(UUID bracketMatchId,
            String publicGameId) {
        throw new UnsupportedOperationException("Tournament bracket game snapshots are not supported");
    }

    /** Creates a tournament game once per challenge, or returns the already-created game. */
    TournamentGame createOrGetTournamentGame(UUID challengeId, GameState requestedGame);

    /** Atomically mutates the latest persisted snapshot after verifying its tournament identity. */
    GameState mutateTournamentGame(UUID challengeId, String publicGameId, UnaryOperator<GameState> mutation);

    default TournamentBracketGameIdentity findTournamentBracketGameIdentityByMatchId(UUID bracketMatchId) {
        throw new UnsupportedOperationException("Tournament bracket game identities are not supported");
    }

    default TournamentBracketGameIdentity findTournamentBracketGameIdentityByPublicId(String publicGameId) {
        throw new UnsupportedOperationException("Tournament bracket game identities are not supported");
    }

    default TournamentBracketGameIdentity findTournamentBracketGameIdentityByPersistedId(long persistedGameId) {
        throw new UnsupportedOperationException("Tournament bracket game identities are not supported");
    }

    /** Creates a bracket game and its identity atomically; retries require the same UUID and initial snapshot. */
    default TournamentBracketGame createOrGetTournamentBracketGame(UUID bracketMatchId, GameState requestedGame) {
        throw new UnsupportedOperationException("Tournament bracket games are not supported");
    }

    /** Mutates the current game while holding locks for the supplied bracket match/public UUID pair. */
    default GameState mutateTournamentBracketGame(UUID bracketMatchId, String publicGameId,
            UnaryOperator<GameState> mutation) {
        throw new UnsupportedOperationException("Tournament bracket games are not supported");
    }

    /** Executes an idempotent command while validating and locking its active bracket match identity. */
    default Object executeTournamentBracketCommand(UUID bracketMatchId, String publicGameId,
            byte[] commandId, byte[] requestHash, long expectedVersion, String commandType,
            String normalizedInput, Supplier<Object> action) {
        throw new UnsupportedOperationException("Tournament bracket commands are not supported");
    }

    GameState save(GameState game);

    Object executeCommand(String gameId, byte[] commandId, byte[] requestHash, long expectedVersion,
            String commandType, String normalizedInput, Supplier<Object> action);
}
