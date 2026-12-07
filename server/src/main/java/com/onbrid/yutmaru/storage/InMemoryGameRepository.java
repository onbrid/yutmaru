package com.onbrid.yutmaru.storage;

import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameCommandConflictException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.NoSuchElementException;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Repository;

@Repository
@Profile("!db")
public class InMemoryGameRepository implements GameRepository {
    private final ConcurrentHashMap<String, GameState> games = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CommandReply> commandReplies = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TournamentGameIdentity> tournamentGamesByChallenge = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TournamentGameIdentity> tournamentGamesByPublicId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, TournamentGameIdentity> tournamentGamesByPersistedId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TournamentBracketGameIdentity> bracketGamesByMatch = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TournamentBracketGameIdentity> bracketGamesByPublicId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, TournamentBracketGameIdentity> bracketGamesByPersistedId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> bracketGameSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> persistedVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> endedAtByPublicId = new ConcurrentHashMap<>();
    private final AtomicLong nextTournamentGameId = new AtomicLong(1);
    private final tools.jackson.databind.ObjectMapper objectMapper;
    private record CommandReply(byte[] requestHash, String responseJson) {}

    @Autowired
    public InMemoryGameRepository(tools.jackson.databind.ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public InMemoryGameRepository() {
        this(tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build());
    }

    @Override
    public GameState findById(String id) {
        GameState game = games.get(id);
        if (game == null) throw new NoSuchElementException("game not found: " + id);
        return game;
    }

    @Override
    public TournamentGame findTournamentGameByChallengeId(UUID challengeId) {
        TournamentGameIdentity identity = tournamentGamesByChallenge.get(challengeId);
        return identity == null ? null : new TournamentGame(identity, findById(identity.publicGameId()));
    }

    @Override
    public TournamentGameIdentity findTournamentGameIdentityByPublicId(String publicGameId) {
        return tournamentGamesByPublicId.get(publicGameId);
    }

    @Override
    public TournamentGameIdentity findTournamentGameIdentityByPersistedId(long persistedGameId) {
        return tournamentGamesByPersistedId.get(persistedGameId);
    }

    @Override
    public synchronized TournamentBracketGameIdentity findTournamentBracketGameIdentityByMatchId(UUID bracketMatchId) {
        return bracketGamesByMatch.get(bracketMatchId);
    }

    @Override
    public synchronized TournamentBracketGameIdentity findTournamentBracketGameIdentityByPublicId(String publicGameId) {
        return bracketGamesByPublicId.get(publicGameId);
    }

    @Override
    public synchronized TournamentBracketGameIdentity findTournamentBracketGameIdentityByPersistedId(long persistedGameId) {
        return bracketGamesByPersistedId.get(persistedGameId);
    }

    @Override
    public synchronized TournamentBracketGame createOrGetTournamentBracketGame(UUID bracketMatchId,
            GameState requestedGame) {
        if (bracketMatchId == null) throw new IllegalArgumentException("bracketMatchId is required");
        String publicId = canonicalPublicId(requestedGame);
        String requestedSnapshot = writeState(requestedGame);
        TournamentBracketGameIdentity existing = bracketGamesByMatch.get(bracketMatchId);
        if (existing != null) {
            if (!existing.publicGameId().equals(publicId)
                    || !sameJson(bracketGameSnapshots.get(bracketMatchId), requestedSnapshot)) {
                throw new IllegalStateException("Bracket match retry conflicts with its persisted identity or snapshot");
            }
            GameState current = games.get(existing.publicGameId());
            if (current == null || bracketGamesByPublicId.get(publicId) != existing
                    || bracketGamesByPersistedId.get(existing.persistedGameId()) != existing) {
                throw new IllegalStateException("Bracket game identity is inconsistent with its persisted game");
            }
            return new TournamentBracketGame(existing, copyState(current));
        }
        if (games.containsKey(publicId) || tournamentGamesByPublicId.containsKey(publicId)
                || bracketGamesByPublicId.containsKey(publicId)) {
            throw new IllegalStateException("Public game UUID is already in use: " + publicId);
        }
        long persistedId = nextTournamentGameId.getAndIncrement();
        TournamentBracketGameIdentity identity = new TournamentBracketGameIdentity(bracketMatchId, publicId, persistedId);
        // Publish all indexes only after every input/conflict check has passed; synchronized readers cannot observe a partial create.
        GameState stored = copyState(requestedGame);
        games.put(publicId, stored);
        persistedVersions.put(publicId, stored.version);
        if ("FINISHED".equals(stored.status)) endedAtByPublicId.put(publicId, Instant.now());
        bracketGameSnapshots.put(bracketMatchId, requestedSnapshot);
        bracketGamesByMatch.put(bracketMatchId, identity);
        bracketGamesByPublicId.put(publicId, identity);
        bracketGamesByPersistedId.put(persistedId, identity);
        return new TournamentBracketGame(identity, copyState(stored));
    }

    @Override
    public synchronized GameState mutateTournamentBracketGame(UUID bracketMatchId, String publicGameId,
            UnaryOperator<GameState> mutation) {
        TournamentBracketGameIdentity identity = bracketGamesByPublicId.get(publicGameId);
        if (identity == null || !identity.bracketMatchId().equals(bracketMatchId)
                || bracketGamesByMatch.get(bracketMatchId) != identity
                || bracketGamesByPersistedId.get(identity.persistedGameId()) != identity) {
            throw new NoSuchElementException("tournament bracket game identity does not match bracket match");
        }
        GameState latest = games.get(publicGameId);
        if (latest == null) throw new NoSuchElementException("game not found: " + publicGameId);
        latest = copyState(latest);
        GameState updated = mutation.apply(latest);
        if (updated == null || !publicGameId.equals(updated.id)) {
            throw new IllegalArgumentException("bracket game mutation must return the same game");
        }
        GameState stored = copyState(updated);
        games.put(publicGameId, stored);
        persistedVersions.put(publicGameId, stored.version);
        if ("FINISHED".equals(stored.status)) endedAtByPublicId.computeIfAbsent(publicGameId, ignored -> Instant.now());
        return copyState(stored);
    }

    @Override
    public synchronized Object executeTournamentBracketCommand(UUID bracketMatchId, String publicGameId,
            byte[] commandId, byte[] requestHash, long expectedVersion, String commandType,
            String normalizedInput, Supplier<Object> action) {
        TournamentBracketGameIdentity identity = bracketGamesByPublicId.get(publicGameId);
        if (identity == null || !identity.bracketMatchId().equals(bracketMatchId)
                || bracketGamesByMatch.get(bracketMatchId) != identity
                || bracketGamesByPersistedId.get(identity.persistedGameId()) != identity)
            throw new NoSuchElementException("tournament bracket game identity does not match bracket match");
        return executeCommand(publicGameId, commandId, requestHash, expectedVersion,
                commandType, normalizedInput, action);
    }

    private String canonicalPublicId(GameState requestedGame) {
        UUID parsed;
        try { parsed = UUID.fromString(requestedGame == null ? "" : requestedGame.id); }
        catch (IllegalArgumentException error) { throw new IllegalArgumentException("Game public ID must be a canonical UUID", error); }
        if (!parsed.toString().equals(requestedGame.id)) throw new IllegalArgumentException("Game public ID must be a canonical UUID");
        return parsed.toString();
    }

    private String writeState(GameState state) {
        try { return objectMapper.writeValueAsString(state); }
        catch (tools.jackson.core.JacksonException error) { throw new IllegalArgumentException("Could not serialize game snapshot", error); }
    }

    private boolean sameJson(String first, String second) {
        if (first == null || second == null) return false;
        try { return objectMapper.readTree(first).equals(objectMapper.readTree(second)); }
        catch (tools.jackson.core.JacksonException error) { throw new IllegalStateException("Persisted bracket game snapshot is invalid", error); }
    }

    @Override
    public synchronized TournamentGame createOrGetTournamentGame(UUID challengeId, GameState requestedGame) {
        if (challengeId == null) throw new IllegalArgumentException("challengeId is required");
        UUID publicId;
        try {
            publicId = UUID.fromString(requestedGame == null ? "" : requestedGame.id);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Game public ID must be a canonical UUID", error);
        }
        if (!publicId.toString().equals(requestedGame.id)) {
            throw new IllegalArgumentException("Game public ID must be a canonical UUID");
        }
        TournamentGameIdentity existing = tournamentGamesByChallenge.get(challengeId);
        if (existing != null) return new TournamentGame(existing, findById(existing.publicGameId()));
        if (games.containsKey(publicId.toString()) || tournamentGamesByPublicId.containsKey(publicId.toString())) {
            throw new IllegalStateException("Public game UUID is already in use: " + publicId);
        }
        long persistedId = nextTournamentGameId.getAndIncrement();
        TournamentGameIdentity identity = new TournamentGameIdentity(challengeId, publicId.toString(), persistedId);
        games.put(publicId.toString(), requestedGame);
        persistedVersions.put(publicId.toString(), requestedGame.version);
        if ("FINISHED".equals(requestedGame.status)) endedAtByPublicId.put(publicId.toString(), Instant.now());
        tournamentGamesByChallenge.put(challengeId, identity);
        tournamentGamesByPublicId.put(publicId.toString(), identity);
        tournamentGamesByPersistedId.put(persistedId, identity);
        return new TournamentGame(identity, requestedGame);
    }

    @Override
    public synchronized GameState mutateTournamentGame(UUID challengeId, String publicGameId,
            UnaryOperator<GameState> mutation) {
        TournamentGameIdentity identity = tournamentGamesByPublicId.get(publicGameId);
        if (identity == null || !identity.challengeId().equals(challengeId)) {
            throw new NoSuchElementException("tournament game identity does not match challenge");
        }
        GameState latest = findById(publicGameId);
        GameState updated = mutation.apply(latest);
        if (updated == null || !publicGameId.equals(updated.id)) {
            throw new IllegalArgumentException("tournament mutation must return the same game");
        }
        games.put(publicGameId, updated);
        persistedVersions.put(publicGameId, updated.version);
        if ("FINISHED".equals(updated.status)) endedAtByPublicId.computeIfAbsent(publicGameId, ignored -> Instant.now());
        return updated;
    }

    @Override
    public synchronized TournamentGameSnapshot findFinishedTournamentGameSnapshot(UUID challengeId, String publicGameId) {
        if (challengeId == null || publicGameId == null) {
            throw new IllegalArgumentException("challengeId and publicGameId are required");
        }
        TournamentGameIdentity identity = tournamentGamesByPublicId.get(publicGameId);
        if (identity == null || !identity.challengeId().equals(challengeId)
                || !publicGameId.equals(identity.publicGameId())
                || tournamentGamesByPersistedId.get(identity.persistedGameId()) != identity) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                    "Tournament challenge, public UUID, and persisted game ID do not identify the same game");
        }
        GameState stored = findById(publicGameId);
        if (!"FINISHED".equals(stored.status)) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.GAME_NOT_FINISHED,
                    "Tournament game is not FINISHED");
        }
        Instant endedAt = endedAtByPublicId.get(publicGameId);
        if (endedAt == null) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.MISSING_ENDED_AT,
                    "Finished tournament game has no persisted server ended_at timestamp");
        }
        Long version = persistedVersions.get(publicGameId);
        if (version == null || stored.version != version) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.VERSION_MISMATCH,
                    "GameState version does not match the persisted game version");
        }
        return new TournamentGameSnapshot(identity, copyState(stored), version, endedAt);
    }

    @Override
    public synchronized TournamentBracketGameSnapshot findFinishedTournamentBracketGameSnapshot(
            UUID bracketMatchId, String publicGameId) {
        if (bracketMatchId == null || publicGameId == null) {
            throw new IllegalArgumentException("bracketMatchId and publicGameId are required");
        }
        TournamentBracketGameIdentity identity = bracketGamesByPublicId.get(publicGameId);
        if (identity == null || !identity.bracketMatchId().equals(bracketMatchId)
                || !publicGameId.equals(identity.publicGameId())
                || bracketGamesByMatch.get(bracketMatchId) != identity
                || bracketGamesByPersistedId.get(identity.persistedGameId()) != identity) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                    "Tournament bracket match, public UUID, and persisted game ID do not identify the same game");
        }
        GameState stored = games.get(publicGameId);
        if (stored == null) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                    "Tournament bracket game identity has no persisted game");
        }
        if (!publicGameId.equals(stored.id)) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                    "Tournament bracket game state ID does not match its public UUID");
        }
        if (!"FINISHED".equals(stored.status)) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.GAME_NOT_FINISHED,
                    "Tournament bracket game is not FINISHED");
        }
        Instant endedAt = endedAtByPublicId.get(publicGameId);
        if (endedAt == null) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.MISSING_ENDED_AT,
                    "Finished tournament bracket game has no persisted server ended_at timestamp");
        }
        Long version = persistedVersions.get(publicGameId);
        if (version == null || stored.version != version) {
            throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.VERSION_MISMATCH,
                    "GameState version does not match the persisted bracket game version");
        }
        return new TournamentBracketGameSnapshot(identity, copyState(stored), version, endedAt);
    }

    @Override
    public synchronized GameState save(GameState game) {
        games.put(game.id, game);
        persistedVersions.put(game.id, game.version);
        if ("FINISHED".equals(game.status)) endedAtByPublicId.computeIfAbsent(game.id, ignored -> Instant.now());
        return game;
    }

    private GameState copyState(GameState state) {
        try { return objectMapper.readValue(objectMapper.writeValueAsString(state), GameState.class); }
        catch (tools.jackson.core.JacksonException error) {
            throw new IllegalStateException("Could not copy persisted tournament game snapshot", error);
        }
    }

    @Override
    public synchronized Object executeCommand(String gameId, byte[] commandId, byte[] requestHash,
            long expectedVersion, String commandType, String normalizedInput, Supplier<Object> action) {
        GameState current = findById(gameId);
        String key = gameId + "\u0000" + HexFormat.of().formatHex(commandId);
        CommandReply previous = commandReplies.get(key);
        if (previous != null) {
            if (!MessageDigest.isEqual(previous.requestHash(), requestHash)) {
                throw new GameCommandConflictException("Idempotency-Key was already used for a different command", current);
            }
            return readJson(previous.responseJson());
        }
        if (expectedVersion >= 0 && current.version != expectedVersion) throw new GameCommandConflictException("Game version is stale", current);
        long versionBefore = current.version;
        Object response = action.get();
        GameState updated = findById(gameId);
        if (updated.version != versionBefore + 1) {
            throw new IllegalStateException("A successful command must increment the game version exactly once");
        }
        String responseJson = writeJson(response);
        commandReplies.put(key, new CommandReply(requestHash.clone(), responseJson));
        return readJson(responseJson);
    }

    private String writeJson(Object value) {
        try { return objectMapper.writeValueAsString(value); }
        catch (tools.jackson.core.JacksonException error) { throw new IllegalArgumentException("Could not serialize command reply", error); }
    }

    private Object readJson(String value) {
        try { return objectMapper.readTree(value); }
        catch (tools.jackson.core.JacksonException error) { throw new IllegalStateException("Stored command reply is invalid", error); }
    }
}
