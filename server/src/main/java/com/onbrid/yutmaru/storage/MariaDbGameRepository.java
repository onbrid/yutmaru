package com.onbrid.yutmaru.storage;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameCommandConflictException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.UUID;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Persists the local game snapshot and its initial relational projections. */
@Repository
@Profile("db")
public class MariaDbGameRepository implements GameRepository {
    private static final String LOCAL_OWNER_NICKNAME = "Yutmaru local game owner";
    private static final String OWNER_LOCK_NAME = "yutmaru:local-owner:v1";
    private static final Logger log = LoggerFactory.getLogger(MariaDbGameRepository.class);
    private static final String SELECT_MATCH_BY_GAME_ID = "SELECT id, room_id FROM game_match WHERE public_id = ?";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final SecureRandom secureRandom = new SecureRandom();

    public MariaDbGameRepository(JdbcTemplate jdbc, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public GameState findById(String id) {
        try {
            String state = jdbc.queryForObject(
                    "SELECT state_json FROM game_match WHERE public_id = ?",
                    String.class, id);
            return readState(state);
        } catch (EmptyResultDataAccessException missing) {
            throw new NoSuchElementException("game not found: " + id);
        }
    }

    @Override
    public TournamentGame findTournamentGameByChallengeId(UUID challengeId) {
        TournamentGameIdentity identity = findTournamentGameIdentityByChallengeId(challengeId);
        if (identity == null) return null;
        return new TournamentGame(identity, findById(identity.publicGameId()));
    }

    @Override
    public TournamentGameIdentity findTournamentGameIdentityByPublicId(String publicGameId) {
        List<TournamentGameIdentity> identities = jdbc.query(
                "SELECT challenge_id, public_game_id, game_id FROM tournament_game_identity WHERE public_game_id = ?",
                (result, row) -> new TournamentGameIdentity(UUID.fromString(result.getString("challenge_id")),
                        result.getString("public_game_id"), result.getLong("game_id")), publicGameId);
        return identities.isEmpty() ? null : identities.get(0);
    }

    @Override
    public TournamentGameIdentity findTournamentGameIdentityByPersistedId(long persistedGameId) {
        List<TournamentGameIdentity> identities = jdbc.query(
                "SELECT challenge_id, public_game_id, game_id FROM tournament_game_identity WHERE game_id = ?",
                (result, row) -> new TournamentGameIdentity(UUID.fromString(result.getString("challenge_id")),
                        result.getString("public_game_id"), result.getLong("game_id")), persistedGameId);
        return identities.isEmpty() ? null : identities.get(0);
    }

    @Override
    public TournamentBracketGameIdentity findTournamentBracketGameIdentityByMatchId(UUID bracketMatchId) {
        List<TournamentBracketGameIdentity> identities = jdbc.query(
                "SELECT bracket_match_id, public_game_id, game_id FROM tournament_bracket_game_identity WHERE bracket_match_id = ?",
                (result, row) -> new TournamentBracketGameIdentity(UUID.fromString(result.getString("bracket_match_id")),
                        result.getString("public_game_id"), result.getLong("game_id")), bracketMatchId.toString());
        return identities.isEmpty() ? null : identities.get(0);
    }

    @Override
    public TournamentBracketGameIdentity findTournamentBracketGameIdentityByPublicId(String publicGameId) {
        List<TournamentBracketGameIdentity> identities = jdbc.query(
                "SELECT bracket_match_id, public_game_id, game_id FROM tournament_bracket_game_identity WHERE public_game_id = ?",
                (result, row) -> new TournamentBracketGameIdentity(UUID.fromString(result.getString("bracket_match_id")),
                        result.getString("public_game_id"), result.getLong("game_id")), publicGameId);
        return identities.isEmpty() ? null : identities.get(0);
    }

    @Override
    public TournamentBracketGameIdentity findTournamentBracketGameIdentityByPersistedId(long persistedGameId) {
        List<TournamentBracketGameIdentity> identities = jdbc.query(
                "SELECT bracket_match_id, public_game_id, game_id FROM tournament_bracket_game_identity WHERE game_id = ?",
                (result, row) -> new TournamentBracketGameIdentity(UUID.fromString(result.getString("bracket_match_id")),
                        result.getString("public_game_id"), result.getLong("game_id")), persistedGameId);
        return identities.isEmpty() ? null : identities.get(0);
    }

    @Override
    public TournamentBracketGame createOrGetTournamentBracketGame(UUID bracketMatchId, GameState requestedGame) {
        if (bracketMatchId == null) throw new IllegalArgumentException("bracketMatchId is required");
        UUID publicId = parseCanonicalPublicId(requestedGame == null ? null : requestedGame.id);
        String requestedSnapshot = writeState(requestedGame);
        return transactions.execute(status -> {
            List<String> lockedMatches = jdbc.query(
                    "SELECT id FROM tournament_bracket_match WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getString("id"), bracketMatchId.toString());
            if (lockedMatches.isEmpty()) throw new NoSuchElementException("tournament bracket match not found: " + bracketMatchId);

            List<BracketGameIdentityRow> existingRows = jdbc.query(
                    "SELECT tgi.bracket_match_id, tgi.public_game_id, tgi.game_id, tgi.initial_snapshot_json, "
                            + "gm.state_json FROM tournament_bracket_game_identity tgi "
                            + "JOIN tournament_bracket_match tbm ON tbm.id=tgi.bracket_match_id "
                            + "AND tbm.public_game_id=tgi.public_game_id AND tbm.game_id=tgi.game_id "
                            + "JOIN game_match gm ON gm.id=tgi.game_id AND gm.public_id=tgi.public_game_id "
                            + "WHERE tgi.bracket_match_id = ? FOR UPDATE",
                    (result, row) -> new BracketGameIdentityRow(
                            new TournamentBracketGameIdentity(UUID.fromString(result.getString("bracket_match_id")),
                                    result.getString("public_game_id"), result.getLong("game_id")),
                            result.getString("initial_snapshot_json"), result.getString("state_json")),
                    bracketMatchId.toString());
            if (!existingRows.isEmpty()) {
                BracketGameIdentityRow row = existingRows.get(0);
                if (!row.identity().publicGameId().equals(publicId.toString())
                        || !sameJson(row.initialSnapshotJson(), requestedSnapshot)) {
                    throw new IllegalStateException("Bracket match retry conflicts with its persisted identity or snapshot");
                }
                return new TournamentBracketGame(row.identity(), readState(row.currentStateJson()));
            }

            List<BracketRef> bracketRows = jdbc.query(
                    "SELECT status, public_game_id, game_id FROM tournament_bracket_match WHERE id = ?",
                    (result, row) -> new BracketRef(result.getString("status"), result.getString("public_game_id"),
                            result.getObject("game_id", Long.class)), bracketMatchId.toString());
            BracketRef bracket = bracketRows.get(0);
            if (!"SCHEDULED".equals(bracket.status()) || bracket.publicGameId() != null || bracket.persistedGameId() != null) {
                throw new IllegalStateException("Bracket match is not available for game creation");
            }
            if (findMatch(publicId.toString()) != null) {
                throw new IllegalStateException("Public game UUID is already in use: " + publicId);
            }

            MatchRef gameMatch = createMatch(requestedGame, requestedSnapshot);
            int linked = jdbc.update("UPDATE tournament_bracket_match SET status = 'ACTIVE', public_game_id = ?, game_id = ?, "
                            + "version_no = version_no + 1 WHERE id = ? AND status = 'SCHEDULED' "
                            + "AND public_game_id IS NULL AND game_id IS NULL",
                    publicId.toString(), gameMatch.matchId(), bracketMatchId.toString());
            if (linked != 1) throw new IllegalStateException("Bracket match could not be linked to its game");
            jdbc.update("INSERT INTO tournament_bracket_game_identity "
                            + "(bracket_match_id, public_game_id, game_id, initial_snapshot_json) VALUES (?, ?, ?, ?)",
                    bracketMatchId.toString(), publicId.toString(), gameMatch.matchId(), requestedSnapshot);
            TournamentBracketGameIdentity identity = new TournamentBracketGameIdentity(
                    bracketMatchId, publicId.toString(), gameMatch.matchId());
            return new TournamentBracketGame(identity, readState(requestedSnapshot));
        });
    }

    @Override
    public GameState mutateTournamentBracketGame(UUID bracketMatchId, String publicGameId,
            UnaryOperator<GameState> mutation) {
        if (bracketMatchId == null) throw new IllegalArgumentException("bracketMatchId is required");
        if (publicGameId == null) throw new IllegalArgumentException("publicGameId is required");
        return transactions.execute(status -> {
            List<String> lockedBracketMatches = jdbc.query(
                    "SELECT status FROM tournament_bracket_match WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getString("status"), bracketMatchId.toString());
            if (lockedBracketMatches.isEmpty()) {
                throw new NoSuchElementException("tournament bracket match not found: " + bracketMatchId);
            }
            if (!"ACTIVE".equals(lockedBracketMatches.get(0)))
                throw new NoSuchElementException("tournament bracket match is not active");
            List<LockedBracketMatch> rows = jdbc.query(
                    "SELECT gm.id, gm.room_id, gm.state_json, gm.state_version, gm.last_event_seq "
                            + "FROM tournament_bracket_game_identity tgi "
                            + "JOIN tournament_bracket_match tbm ON tbm.id=tgi.bracket_match_id "
                            + "AND tbm.public_game_id=tgi.public_game_id AND tbm.game_id=tgi.game_id "
                            + "JOIN game_match gm ON gm.id=tgi.game_id AND gm.public_id=tgi.public_game_id "
                            + "WHERE tgi.bracket_match_id = ? AND tgi.public_game_id = ? FOR UPDATE",
                    (result, row) -> new LockedBracketMatch(result.getLong("id"), result.getLong("room_id"),
                            result.getString("state_json"), result.getLong("state_version"),
                            result.getLong("last_event_seq")), bracketMatchId.toString(), publicGameId);
            if (rows.isEmpty()) throw new NoSuchElementException("tournament bracket game identity does not match bracket match");
            LockedBracketMatch locked = rows.get(0);
            GameState latest = readState(locked.stateJson());
            String beforeJson = writeState(latest);
            GameState updated = mutation.apply(latest);
            if (updated == null || !publicGameId.equals(updated.id)) {
                throw new IllegalArgumentException("bracket game mutation must return the same game");
            }
            String updatedJson = writeState(updated);
            if (!beforeJson.equals(updatedJson)) {
                updateMatch(updated, updatedJson, new MatchRef(locked.matchId(), locked.roomId()));
            }
            return updated;
        });
    }

    private boolean sameJson(String stored, String requested) {
        try { return objectMapper.readTree(stored).equals(objectMapper.readTree(requested)); }
        catch (JacksonException error) { throw new IllegalStateException("Persisted bracket game snapshot is invalid", error); }
    }

    private record BracketGameIdentityRow(TournamentBracketGameIdentity identity,
            String initialSnapshotJson, String currentStateJson) {}
    private record BracketRef(String status, String publicGameId, Long persistedGameId) {}
    private record LockedBracketMatch(long matchId, long roomId, String stateJson, long stateVersion, long lastEventSeq) {}

    @Override
    public TournamentGameSnapshot findFinishedTournamentGameSnapshot(UUID challengeId, String publicGameId) {
        if (challengeId == null || publicGameId == null) {
            throw new IllegalArgumentException("challengeId and publicGameId are required");
        }
        return transactions.execute(status -> {
            List<FinishedTournamentGameRow> rows = jdbc.query("SELECT tgi.challenge_id, tgi.public_game_id, "
                            + "tgi.game_id, gm.status, gm.state_json, gm.state_version, gm.ended_at "
                            + "FROM tournament_game_identity tgi "
                            + "JOIN tournament_challenge tc ON tc.id=tgi.challenge_id AND tc.game_id=tgi.game_id "
                            + "JOIN game_match gm ON gm.id=tgi.game_id AND gm.public_id=tgi.public_game_id "
                            + "WHERE tgi.challenge_id=? AND tgi.public_game_id=? FOR UPDATE",
                    (result, row) -> new FinishedTournamentGameRow(
                            UUID.fromString(result.getString("challenge_id")), result.getString("public_game_id"),
                            result.getLong("game_id"), result.getString("status"), result.getString("state_json"),
                            result.getLong("state_version"), result.getObject("ended_at", java.time.LocalDateTime.class)),
                    challengeId.toString(), publicGameId);
            if (rows.isEmpty()) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                        "Tournament challenge, public UUID, and persisted game ID do not identify the same game");
            }
            FinishedTournamentGameRow row = rows.get(0);
            GameState game = readState(row.stateJson());
            if (!row.matchStatus().equals(game.status)) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.STATUS_MISMATCH,
                        "Persisted game_match status does not match the GameState status");
            }
            if (!"FINISHED".equals(row.matchStatus())) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.GAME_NOT_FINISHED,
                        "Tournament game is not FINISHED");
            }
            if (!"FINISHED".equals(game.status)) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.GAME_NOT_FINISHED,
                        "Tournament game is not FINISHED");
            }
            if (row.endedAt() == null) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.MISSING_ENDED_AT,
                        "Finished tournament game has no persisted server ended_at timestamp");
            }
            if (game.version != row.stateVersion()) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.VERSION_MISMATCH,
                        "GameState version does not match the persisted game version");
            }
            TournamentGameIdentity identity = new TournamentGameIdentity(row.challengeId(), row.publicGameId(), row.gameId());
            return new TournamentGameSnapshot(identity, game, row.stateVersion(),
                    row.endedAt().toInstant(java.time.ZoneOffset.UTC));
        });
    }

    @Override
    public TournamentBracketGameSnapshot findFinishedTournamentBracketGameSnapshot(
            UUID bracketMatchId, String publicGameId) {
        if (bracketMatchId == null || publicGameId == null) {
            throw new IllegalArgumentException("bracketMatchId and publicGameId are required");
        }
        return transactions.execute(status -> {
            List<FinishedTournamentBracketGameRow> rows = jdbc.query("SELECT tgi.bracket_match_id, "
                            + "tgi.public_game_id, tgi.game_id, gm.status, gm.state_json, gm.state_version, gm.ended_at "
                            + "FROM tournament_bracket_game_identity tgi "
                            + "JOIN tournament_bracket_match tbm ON tbm.id=tgi.bracket_match_id "
                            + "AND tbm.public_game_id=tgi.public_game_id AND tbm.game_id=tgi.game_id "
                            + "JOIN game_match gm ON gm.id=tgi.game_id AND gm.public_id=tgi.public_game_id "
                            + "WHERE tgi.bracket_match_id=? AND tgi.public_game_id=? FOR UPDATE",
                    (result, row) -> new FinishedTournamentBracketGameRow(
                            UUID.fromString(result.getString("bracket_match_id")), result.getString("public_game_id"),
                            result.getLong("game_id"), result.getString("status"), result.getString("state_json"),
                            result.getLong("state_version"),
                            result.getObject("ended_at", java.time.LocalDateTime.class)),
                    bracketMatchId.toString(), publicGameId);
            if (rows.isEmpty()) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                        "Tournament bracket match, public UUID, and persisted game ID do not identify the same game");
            }
            FinishedTournamentBracketGameRow row = rows.get(0);
            GameState game = readState(row.stateJson());
            if (!row.publicGameId().equals(game.id)) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                        "Persisted GameState UUID does not match the tournament bracket game identity");
            }
            if (!row.matchStatus().equals(game.status)) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.STATUS_MISMATCH,
                        "Persisted game_match status does not match the GameState status");
            }
            if (!"FINISHED".equals(row.matchStatus()) || !"FINISHED".equals(game.status)) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.GAME_NOT_FINISHED,
                        "Tournament bracket game is not FINISHED");
            }
            if (row.endedAt() == null) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.MISSING_ENDED_AT,
                        "Finished tournament bracket game has no persisted server ended_at timestamp");
            }
            if (game.version != row.stateVersion()) {
                throw new TournamentGameSnapshotException(TournamentGameSnapshotFailure.VERSION_MISMATCH,
                        "GameState version does not match the persisted game version");
            }
            TournamentBracketGameIdentity identity = new TournamentBracketGameIdentity(
                    row.bracketMatchId(), row.publicGameId(), row.gameId());
            return new TournamentBracketGameSnapshot(identity, game, row.stateVersion(),
                    row.endedAt().toInstant(java.time.ZoneOffset.UTC));
        });
    }

    private record FinishedTournamentBracketGameRow(UUID bracketMatchId, String publicGameId, long gameId,
            String matchStatus, String stateJson, long stateVersion, java.time.LocalDateTime endedAt) {}

    private record FinishedTournamentGameRow(UUID challengeId, String publicGameId, long gameId,
            String matchStatus, String stateJson, long stateVersion, java.time.LocalDateTime endedAt) {}

    private TournamentGameIdentity findTournamentGameIdentityByChallengeId(UUID challengeId) {
        List<TournamentGameIdentity> identities = jdbc.query(
                "SELECT challenge_id, public_game_id, game_id FROM tournament_game_identity WHERE challenge_id = ?",
                (result, row) -> new TournamentGameIdentity(UUID.fromString(result.getString("challenge_id")),
                        result.getString("public_game_id"), result.getLong("game_id")), challengeId.toString());
        return identities.isEmpty() ? null : identities.get(0);
    }

    @Override
    public TournamentGame createOrGetTournamentGame(UUID challengeId, GameState requestedGame) {
        if (challengeId == null) throw new IllegalArgumentException("challengeId is required");
        UUID publicId = parseCanonicalPublicId(requestedGame == null ? null : requestedGame.id);
        return transactions.execute(status -> {
            List<String> tournamentIds = jdbc.query(
                    "SELECT tournament_id FROM tournament_challenge WHERE id = ?",
                    (result, row) -> result.getString(1), challengeId.toString());
            if (tournamentIds.isEmpty()) throw new NoSuchElementException("tournament challenge not found: " + challengeId);
            List<String> lockedTournaments = jdbc.query(
                    "SELECT id FROM tournament WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getString(1), tournamentIds.get(0));
            if (lockedTournaments.isEmpty()) throw new NoSuchElementException("tournament not found: " + tournamentIds.get(0));

            List<ChallengeRef> challenges = jdbc.query(
                    "SELECT game_id, status FROM tournament_challenge WHERE id = ? FOR UPDATE",
                    (result, row) -> new ChallengeRef(result.getObject("game_id", Long.class), result.getString("status")),
                    challengeId.toString());
            if (challenges.isEmpty()) throw new NoSuchElementException("tournament challenge not found: " + challengeId);
            ChallengeRef challenge = challenges.get(0);
            TournamentGameIdentity existing = findTournamentGameIdentityByChallengeId(challengeId);
            if (existing != null) {
                if (challenge.persistedGameId() != null && challenge.persistedGameId() != existing.persistedGameId()) {
                    throw new IllegalStateException("Challenge game reference conflicts with its durable identity");
                }
                linkChallengeToGame(challengeId, existing.persistedGameId());
                return new TournamentGame(existing, findById(existing.publicGameId()));
            }
            if (!"ACCEPTED".equals(challenge.status())) {
                throw new IllegalStateException("Tournament challenge is not accepted: " + challengeId);
            }
            if (challenge.persistedGameId() != null) {
                throw new IllegalStateException("Challenge already references a game without a public identity mapping");
            }

            if (findMatch(publicId.toString()) != null
                    || findTournamentGameIdentityByPublicId(publicId.toString()) != null) {
                throw new IllegalStateException("Public game UUID is already in use: " + publicId);
            }
            long numericId = createMatch(requestedGame, writeState(requestedGame)).matchId();
            jdbc.update("INSERT INTO tournament_game_identity (challenge_id, public_game_id, game_id) VALUES (?, ?, ?)",
                    challengeId.toString(), publicId.toString(), numericId);
            linkChallengeToGame(challengeId, numericId);
            TournamentGameIdentity identity = new TournamentGameIdentity(challengeId, publicId.toString(), numericId);
            return new TournamentGame(identity, requestedGame);
        });
    }

    @Override
    public GameState mutateTournamentGame(UUID challengeId, String publicGameId,
            UnaryOperator<GameState> mutation) {
        if (challengeId == null) throw new IllegalArgumentException("challengeId is required");
        if (publicGameId == null) throw new IllegalArgumentException("publicGameId is required");
        return transactions.execute(status -> {
            List<LockedMatch> matches = jdbc.query("SELECT gm.id, gm.room_id, gm.state_json, gm.state_version, "
                            + "gm.last_event_seq FROM game_match gm JOIN tournament_game_identity tgi "
                            + "ON tgi.game_id = gm.id WHERE gm.public_id = ? AND tgi.challenge_id = ? FOR UPDATE",
                    (result, row) -> new LockedMatch(result.getLong("id"), result.getLong("room_id"),
                            result.getString("state_json"), result.getLong("state_version"),
                            result.getLong("last_event_seq")), publicGameId, challengeId.toString());
            if (matches.isEmpty()) throw new NoSuchElementException("tournament game identity does not match challenge");
            LockedMatch locked = matches.get(0);
            GameState latest = readState(locked.stateJson());
            String beforeJson = writeState(latest);
            GameState updated = mutation.apply(latest);
            if (updated == null || !publicGameId.equals(updated.id)) {
                throw new IllegalArgumentException("tournament mutation must return the same game");
            }
            String updatedJson = writeState(updated);
            if (!beforeJson.equals(updatedJson)) {
                updateMatch(updated, updatedJson, new MatchRef(locked.matchId(), locked.roomId()));
            }
            return updated;
        });
    }

    private void linkChallengeToGame(UUID challengeId, long numericId) {
        int changed = jdbc.update("UPDATE tournament_challenge SET game_id = ? "
                        + "WHERE id = ? AND (game_id IS NULL OR game_id = ?)",
                numericId, challengeId.toString(), numericId);
        if (changed == 1) return;
        Long persisted = jdbc.queryForObject("SELECT game_id FROM tournament_challenge WHERE id = ?",
                Long.class, challengeId.toString());
        if (persisted == null || persisted != numericId) {
            throw new IllegalStateException("Tournament challenge game reference could not be persisted");
        }
    }

    private UUID parseCanonicalPublicId(String publicId) {
        if (publicId == null) throw new IllegalArgumentException("Game public UUID is required");
        try {
            UUID parsed = UUID.fromString(publicId);
            if (!parsed.toString().equals(publicId)) throw new IllegalArgumentException("Game public UUID must be canonical lowercase UUID");
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Game public ID must be a canonical UUID", error);
        }
    }

    @Override
    public GameState save(GameState game) {
        String stateJson = writeState(game);
        transactions.executeWithoutResult(status -> {
            MatchRef match = findMatch(game.id);
            if (match == null) {
                createMatch(game, stateJson);
            } else {
                updateMatch(game, stateJson, match);
            }
        });
        return game;
    }

    @Override
    public Object executeCommand(String gameId, byte[] commandId, byte[] requestHash, long expectedVersion,
            String commandType, String normalizedInput, Supplier<Object> action) {
        return transactions.execute(status -> {
            MatchRef ref = findMatch(gameId);
            if (ref == null) throw new NoSuchElementException("game not found: " + gameId);
            List<LockedMatch> matches = jdbc.query("SELECT id, room_id, state_json, state_version, last_event_seq FROM game_match "
                            + "WHERE id = ? FOR UPDATE",
                    (result, row) -> new LockedMatch(result.getLong("id"), result.getLong("room_id"),
                            result.getString("state_json"), result.getLong("state_version"), result.getLong("last_event_seq")), ref.matchId());
            if (matches.isEmpty()) throw new NoSuchElementException("game not found: " + gameId);
            LockedMatch match = matches.get(0);
            GameState current = readState(match.stateJson());

            List<StoredCommand> previous = jdbc.query("SELECT request_hash, reply_json FROM match_command "
                            + "WHERE match_id = ? AND command_id = ? FOR UPDATE",
                    (result, row) -> new StoredCommand(result.getBytes("request_hash"), result.getString("reply_json")),
                    match.matchId(), commandId);
            if (!previous.isEmpty()) {
                StoredCommand stored = previous.get(0);
                if (!MessageDigest.isEqual(stored.requestHash(), requestHash)) {
                    throw new GameCommandConflictException("Idempotency-Key was already used for a different command", current);
                }
                return readJsonNode(stored.replyJson());
            }
            if (expectedVersion >= 0 && (current.version != expectedVersion || match.stateVersion() != expectedVersion)) {
                throw new GameCommandConflictException("Game version is stale", current);
            }

            GameState before = readState(match.stateJson());
            Object response = action.get();
            GameState updated = findById(gameId);
            if (updated.version != current.version + 1) {
                throw new IllegalStateException("A successful command must increment the game version exactly once");
            }
            String replyJson = writeJson(response);
            int inserted = jdbc.update("INSERT INTO match_command "
                            + "(match_id, command_id, request_hash, version_after, reply_json) VALUES (?, ?, ?, ?, ?)",
                    match.matchId(), commandId, requestHash, updated.version, replyJson);
            if (inserted != 1) throw new IllegalStateException("Command reply was not persisted");
            writeCommandEvents(match, commandId, commandType, normalizedInput, before, updated);
            return readJsonNode(replyJson);
        });
    }

    @Override
    public Object executeTournamentBracketCommand(UUID bracketMatchId, String publicGameId,
            byte[] commandId, byte[] requestHash, long expectedVersion, String commandType,
            String normalizedInput, Supplier<Object> action) {
        if (bracketMatchId == null || publicGameId == null)
            throw new IllegalArgumentException("bracketMatchId and publicGameId are required");
        return transactions.execute(status -> {
            List<String> tournamentIds = jdbc.query(
                    "SELECT tournament_id FROM tournament_bracket_match WHERE id = ?",
                    (result, row) -> result.getString(1), bracketMatchId.toString());
            if (tournamentIds.isEmpty()) throw new NoSuchElementException("tournament bracket match not found");
            List<String> lockedTournament = jdbc.query("SELECT status FROM tournament WHERE id = ? FOR UPDATE",
                    (result, row) -> result.getString(1), tournamentIds.get(0));
            if (lockedTournament.isEmpty()) throw new NoSuchElementException("tournament not found");
            List<String> lockedMatches = jdbc.query(
                    "SELECT status FROM tournament_bracket_match WHERE id = ? AND tournament_id = ? FOR UPDATE",
                    (result, row) -> result.getString(1), bracketMatchId.toString(), tournamentIds.get(0));
            if (lockedMatches.isEmpty()) throw new NoSuchElementException("tournament bracket match not found");
            TournamentBracketGameIdentity identity = findTournamentBracketGameIdentityByMatchId(bracketMatchId);
            if (identity == null || !identity.bracketMatchId().equals(bracketMatchId)
                    || !publicGameId.equals(identity.publicGameId()))
                throw new NoSuchElementException("tournament bracket game identity does not match bracket match");

            MatchRef ref = findMatch(publicGameId);
            if (ref == null) throw new NoSuchElementException("game not found");
            List<LockedMatch> matches = jdbc.query("SELECT id, room_id, state_json, state_version, last_event_seq "
                            + "FROM game_match WHERE id = ? AND public_id = ? FOR UPDATE",
                    (result, row) -> new LockedMatch(result.getLong("id"), result.getLong("room_id"),
                            result.getString("state_json"), result.getLong("state_version"),
                            result.getLong("last_event_seq")), ref.matchId(), publicGameId);
            if (matches.isEmpty()) throw new NoSuchElementException("tournament bracket game not found");
            LockedMatch match = matches.get(0);
            GameState current = readState(match.stateJson());
            List<StoredCommand> previous = jdbc.query("SELECT request_hash, reply_json FROM match_command "
                            + "WHERE match_id = ? AND command_id = ? FOR UPDATE",
                    (result, row) -> new StoredCommand(result.getBytes("request_hash"), result.getString("reply_json")),
                    match.matchId(), commandId);
            if (!previous.isEmpty()) {
                StoredCommand stored = previous.get(0);
                if (!MessageDigest.isEqual(stored.requestHash(), requestHash))
                    throw new GameCommandConflictException(
                            "Idempotency-Key was already used for a different command", current);
                return readJsonNode(stored.replyJson());
            }
            if ("COMPLETED".equals(lockedTournament.get(0)) || "CANCELLED".equals(lockedTournament.get(0)))
                throw new NoSuchElementException("tournament is not active");
            if (!"ACTIVE".equals(lockedMatches.get(0)))
                throw new NoSuchElementException("tournament bracket match is not active");
            if (expectedVersion >= 0 && (current.version != expectedVersion || match.stateVersion() != expectedVersion))
                throw new GameCommandConflictException("Game version is stale", current);
            GameState before = readState(match.stateJson());
            Object response = action.get();
            GameState updated = findById(publicGameId);
            if (updated.version != current.version + 1)
                throw new IllegalStateException("A successful command must increment the game version exactly once");
            int inserted = jdbc.update("INSERT INTO match_command "
                            + "(match_id, command_id, request_hash, version_after, reply_json) VALUES (?, ?, ?, ?, ?)",
                    match.matchId(), commandId, requestHash, updated.version, writeJson(response));
            if (inserted != 1) throw new IllegalStateException("Command reply was not persisted");
            writeCommandEvents(match, commandId, commandType, normalizedInput, before, updated);
            return readJsonNode(writeJson(response));
        });
    }

    private tools.jackson.databind.JsonNode readJsonNode(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JacksonException error) {
            throw new IllegalStateException("Persisted command reply is invalid", error);
        }
    }

    private MatchRef findMatch(String gameId) {
        List<MatchRef> matches = jdbc.query(SELECT_MATCH_BY_GAME_ID,
                (result, row) -> new MatchRef(result.getLong("id"), result.getLong("room_id")), gameId);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private MatchRef createMatch(GameState game, String stateJson) {
        long ownerId = ensureLocalOwner();
        byte[] joinCode = new byte[32];
        secureRandom.nextBytes(joinCode);
        String settingsJson = writeJson(Map.of(
                "schemaVersion", 1,
                "teamLimit", game.teams.size(),
                "piecesPerTeam", game.piecesPerTeam,
                "playersPerTeam", game.teams.stream().mapToInt(team -> team.participantCapacity).max().orElse(0),
                "backDoEnabled", game.backDoEnabled,
                "noPiecesPolicy", game.noPiecesPolicy.name(),
                "startBackDoPolicy", game.startBackDoPolicy.name()));
        long roomId = insertAndGetId("INSERT INTO room "
                + "(host_user_id, join_code, mode, visibility, status, settings_json) "
                + "VALUES (?, ?, 'ONLINE', 'INVITE', ?, ?)", ownerId, joinCode,
                "LOBBY".equals(game.status) ? "LOBBY" : "PLAYING", settingsJson);

        String rulesJson = writeJson(Map.of(
                "schemaVersion", 1,
                "ownerUserId", ownerId,
                "piecesPerTeam", game.piecesPerTeam,
                "backDoEnabled", game.backDoEnabled,
                "noPiecesPolicy", game.noPiecesPolicy.name(),
                "startBackDoPolicy", game.startBackDoPolicy.name()));
        String matchStatus = game.determiningTeamOrder ? "ORDERING" : "ACTIVE";
        long matchId = insertAndGetId("INSERT INTO game_match "
                + "(public_id, room_id, round_no, status, rules_json, state_json, state_version, started_at) "
                + "VALUES (?, ?, 1, ?, ?, ?, ?, ?)", game.id, roomId, matchStatus, rulesJson, stateJson, game.version,
                Timestamp.from(game.createdAt == null ? Instant.now() : game.createdAt));
        insertInitialSnapshot(game, roomId, matchId);
        return new MatchRef(matchId, roomId);
    }

    private long ensureLocalOwner() {
        Integer acquired = jdbc.queryForObject("SELECT GET_LOCK(?, 10)", Integer.class, OWNER_LOCK_NAME);
        if (acquired == null || acquired != 1) {
            throw new IllegalStateException("Could not acquire the local game owner lock");
        }
        try {
            List<Long> existing = jdbc.query("SELECT u.id FROM app_user u "
                            + "WHERE BINARY u.nickname = BINARY ? "
                            + "AND NOT EXISTS (SELECT 1 FROM login_identity li WHERE li.user_id = u.id) "
                            + "ORDER BY u.id LIMIT 1",
                    (result, row) -> result.getLong(1), LOCAL_OWNER_NICKNAME);
            long ownerId = existing.isEmpty()
                    ? insertAndGetId("INSERT INTO app_user (nickname) VALUES (?)", LOCAL_OWNER_NICKNAME)
                    : existing.get(0);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    releaseLocalOwnerLock();
                }
            });
            return ownerId;
        } catch (RuntimeException error) {
            releaseLocalOwnerLock();
            throw error;
        }
    }

    private void releaseLocalOwnerLock() {
        try {
            Integer released = jdbc.queryForObject("SELECT RELEASE_LOCK(?)", Integer.class, OWNER_LOCK_NAME);
            if (released == null || released != 1) {
                log.warn("MariaDB did not confirm release of the local game owner lock");
            }
        } catch (RuntimeException error) {
            log.warn("Could not release the local game owner lock; MariaDB releases it when the connection closes", error);
        }
    }

    private void insertInitialSnapshot(GameState game, long roomId, long matchId) {
        int memberNo = 0;
        int playerNo = 0;
        for (var team : game.teams) {
            int teamNo = team.inputIndex + 1;
            jdbc.update("INSERT INTO room_team (room_id, team_no, team_name) VALUES (?, ?, ?)",
                    roomId, teamNo, team.name);
            jdbc.update("INSERT INTO match_team (match_id, team_no, name_snapshot, finish_rank) VALUES (?, ?, ?, ?)",
                    matchId, teamNo, team.name, nullableRank(team.rank));
            for (int seat = 1; seat <= team.participants.size(); seat++) {
                String participant = team.participants.get(seat - 1);
                if (participant == null || participant.isBlank()) continue;
                memberNo++;
                playerNo++;
                jdbc.update("INSERT INTO room_member "
                                + "(room_id, member_no, kind, display_name, team_no, seat_no, ready_flag) "
                                + "VALUES (?, ?, 'LOCAL', ?, ?, ?, 1)",
                        roomId, memberNo, participant, teamNo, seat);
                jdbc.update("INSERT INTO match_player "
                                + "(match_id, player_no, team_no, seat_no, name_snapshot, kind) "
                                + "VALUES (?, ?, ?, ?, ?, 'LOCAL')",
                        matchId, playerNo, teamNo, seat, participant);
            }
            for (int pieceNo = 1; pieceNo <= team.pieces.size(); pieceNo++) {
                var piece = team.pieces.get(pieceNo - 1);
                insertPiece(matchId, teamNo, pieceNo, piece);
            }
        }
    }

    private void updateMatch(GameState game, String stateJson, MatchRef match) {
        String matchStatus = "FINISHED".equals(game.status)
                ? "FINISHED" : game.determiningTeamOrder ? "ORDERING" : "ACTIVE";
        int matchRows = jdbc.update("UPDATE game_match SET status = ?, state_json = ?, state_version = ?, "
                        + "ended_at = CASE WHEN ? = 'FINISHED' THEN COALESCE(ended_at, CURRENT_TIMESTAMP(6)) "
                        + "ELSE NULL END WHERE id = ?",
                matchStatus, stateJson, game.version, matchStatus, match.matchId());
        if (matchRows != 1) throw new IllegalStateException("Persisted game was not found: " + match.matchId());
        int roomRows = jdbc.update("UPDATE room SET status = ?, version_no = version_no + 1 WHERE id = ?",
                "FINISHED".equals(game.status) ? "RESULT" : "LOBBY".equals(game.status) ? "LOBBY" : "PLAYING", match.roomId());
        if (roomRows != 1) throw new IllegalStateException("Persisted game room was not found: " + match.roomId());
        ensureParticipantSnapshots(game, match);
        for (var team : game.teams) {
            int teamNo = team.inputIndex + 1;
            int teamRows = jdbc.update("UPDATE match_team SET finish_rank = ?, capture_count = ?, captured_pieces = ?, stack_count = ? "
                            + "WHERE match_id = ? AND team_no = ?",
                    nullableRank(team.rank), team.captureCount, team.capturedPieces, team.stackCount, match.matchId(), teamNo);
            if (teamRows != 1) throw new IllegalStateException("Persisted game team was not found: " + teamNo);
            for (int pieceNo = 1; pieceNo <= team.pieces.size(); pieceNo++) {
                insertPieceUpdate(match.matchId(), teamNo, pieceNo, team.pieces.get(pieceNo - 1));
            }
        }
    }

    private void ensureParticipantSnapshots(GameState game, MatchRef match) {
        int nextMemberNo = jdbc.queryForObject("SELECT COALESCE(MAX(member_no), 0) + 1 FROM room_member WHERE room_id = ?",
                Integer.class, match.roomId());
        int nextPlayerNo = jdbc.queryForObject("SELECT COALESCE(MAX(player_no), 0) + 1 FROM match_player WHERE match_id = ?",
                Integer.class, match.matchId());
        for (var team : game.teams) {
            int teamNo = team.inputIndex + 1;
            for (int seat = 1; seat <= team.participants.size(); seat++) {
                String participant = team.participants.get(seat - 1);
                if (participant == null || participant.isBlank()) continue;
                Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM match_player WHERE match_id = ? AND team_no = ? AND seat_no = ?",
                        Integer.class, match.matchId(), teamNo, seat);
                if (exists != null && exists > 0) continue;
                jdbc.update("INSERT INTO room_member (room_id, member_no, kind, display_name, team_no, seat_no, ready_flag) "
                                + "VALUES (?, ?, 'LOCAL', ?, ?, ?, 0)",
                        match.roomId(), nextMemberNo++, participant, teamNo, seat);
                jdbc.update("INSERT INTO match_player (match_id, player_no, team_no, seat_no, name_snapshot, kind) "
                                + "VALUES (?, ?, ?, ?, ?, 'LOCAL')",
                        match.matchId(), nextPlayerNo++, teamNo, seat, participant);
            }
        }
    }

    private void insertPiece(long matchId, int teamNo, int pieceNo, com.onbrid.yutmaru.api.GameModels.Piece piece) {
        jdbc.update("INSERT INTO match_piece (match_id, team_no, piece_no, location, node_no, route_json) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                matchId, teamNo, pieceNo, pieceLocation(piece), nullablePosition(piece), routeJson(piece));
    }

    private void insertPieceUpdate(long matchId, int teamNo, int pieceNo,
            com.onbrid.yutmaru.api.GameModels.Piece piece) {
        int changed = jdbc.update("UPDATE match_piece SET location = ?, node_no = ?, route_json = ? "
                        + "WHERE match_id = ? AND team_no = ? AND piece_no = ?",
                pieceLocation(piece), nullablePosition(piece), routeJson(piece), matchId, teamNo, pieceNo);
        if (changed != 1) {
            throw new IllegalStateException("Persisted game piece was not found: " + teamNo + "/" + pieceNo);
        }
    }

    private String pieceLocation(com.onbrid.yutmaru.api.GameModels.Piece piece) {
        if (piece.finished || piece.position == -2) return "DONE";
        return piece.position < 0 ? "WAIT" : "BOARD";
    }

    private Integer nullablePosition(com.onbrid.yutmaru.api.GameModels.Piece piece) {
        return pieceLocation(piece).equals("BOARD") ? piece.position : null;
    }

    private String routeJson(com.onbrid.yutmaru.api.GameModels.Piece piece) {
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("v", 1);
        route.put("origin", "NORMAL");
        route.put("path", piece.trail);
        route.put("startArrival", null);
        return writeJson(route);
    }

    private Integer nullableRank(int rank) {
        return rank == 0 ? null : rank;
    }

    private void writeCommandEvents(LockedMatch match, byte[] commandId, String commandType, String normalizedInput,
            GameState before, GameState after) {
        String key = new String(commandId, java.nio.charset.StandardCharsets.US_ASCII);
        int turnOwner = resolvePlayerNo(match.matchId(), before);
        List<Map<String, Object>> moved = new java.util.ArrayList<>();
        List<Map<String, Object>> captured = new java.util.ArrayList<>();
        List<Map<String, Object>> finished = new java.util.ArrayList<>();
        for (int teamIndex = 0; teamIndex < Math.min(before.teams.size(), after.teams.size()); teamIndex++) {
            var oldTeam = before.teams.get(teamIndex);
            var newTeam = after.teams.get(teamIndex);
            for (int pieceIndex = 0; pieceIndex < Math.min(oldTeam.pieces.size(), newTeam.pieces.size()); pieceIndex++) {
                var oldPiece = oldTeam.pieces.get(pieceIndex);
                var newPiece = newTeam.pieces.get(pieceIndex);
                if (oldPiece.position != newPiece.position || oldPiece.finished != newPiece.finished) {
                    moved.add(Map.of("teamId", newTeam.id, "pieceId", newPiece.id, "from", oldPiece.position,
                            "to", newPiece.position, "finished", newPiece.finished, "route", List.copyOf(newPiece.trail)));
                    if (!oldPiece.finished && newPiece.finished) finished.add(Map.of("teamId", newTeam.id, "pieceId", newPiece.id));
                    if (teamIndex != before.activeTeam && oldPiece.position >= 0 && newPiece.position == -1) {
                        captured.add(Map.of("teamId", oldTeam.id, "pieceId", oldPiece.id, "from", oldPiece.position));
                    }
                }
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schemaVersion", 1);
        summary.put("commandType", commandType);
        summary.put("normalizedInput", normalizedInput);
        summary.put("versionBefore", before.version);
        summary.put("versionAfter", after.version);
        summary.put("stateAfter", after);
        if ("MOVE".equals(commandType)) summary.put("movedPieces", moved);
        if (!captured.isEmpty()) summary.put("capturedPieces", captured);
        summary.put("pendingResultsAfter", after.pendingResults);
        List<EventToWrite> events = new java.util.ArrayList<>();
        events.add(new EventToWrite(commandType, summary));
        if (!captured.isEmpty()) events.add(new EventToWrite("CAPTURE", Map.of("schemaVersion", 1, "pieces", captured)));
        List<Map<String, Object>> activeTeamMoved = moved.stream()
                .filter(item -> before.teams.get(before.activeTeam).id.equals(item.get("teamId"))).toList();
        if (activeTeamMoved.size() > 1 && "MOVE".equals(commandType)) {
            events.add(new EventToWrite("STACK", Map.of("schemaVersion", 1, "pieces", activeTeamMoved)));
        }
        if (!finished.isEmpty()) events.add(new EventToWrite("FINISH", Map.of("schemaVersion", 1, "pieces", finished,
                "ranks", after.teams.stream().filter(team -> team.rank > 0)
                        .map(team -> Map.of("teamId", team.id, "rank", team.rank)).toList(),
                "gameFinished", "FINISHED".equals(after.status))));
        long seq = match.lastEventSeq();
        Timestamp occurredAt = Timestamp.from(Instant.now());
        for (EventToWrite event : events) {
            int inserted = jdbc.update("INSERT INTO match_event (match_id, seq_no, command_id, turn_no, turn_owner, acted_by, event_type, body_json, occurred_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    match.matchId(), ++seq, commandId, before.turnNo, turnOwner, turnOwner, event.type(),
                    writeJson(event.body()), occurredAt);
            if (inserted != 1) throw new IllegalStateException("Game event was not persisted");
        }
        int updated = jdbc.update("UPDATE game_match SET last_event_seq = ? WHERE id = ? AND last_event_seq = ?",
                seq, match.matchId(), match.lastEventSeq());
        if (updated != 1) throw new IllegalStateException("Game event sequence changed while locked");
    }

    private int resolvePlayerNo(long matchId, GameState before) {
        if (before.teams.isEmpty()) throw new IllegalStateException("Turn owner team is missing");
        var team = before.teams.get(before.activeTeam);
        int seatNo = team.participantIndex + 1;
        List<Integer> players = jdbc.query("SELECT player_no FROM match_player WHERE match_id = ? AND team_no = ? AND seat_no = ?",
                (result, row) -> result.getInt("player_no"), matchId, team.inputIndex + 1, seatNo);
        if (players.size() != 1) throw new IllegalStateException("Turn owner player was not found: team/seat " + (team.inputIndex + 1) + "/" + seatNo);
        return players.get(0);
    }

    private record EventToWrite(String type, Map<String, Object> body) {}

    private long insertAndGetId(String sql, Object... values) {
        jdbc.update(sql, values);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        if (id == null) throw new IllegalStateException("Database did not return a generated identifier");
        return id;
    }

    private String writeState(GameState game) {
        return writeJson(game);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException error) {
            throw new IllegalArgumentException("Could not serialize game state for persistence", error);
        }
    }

    private GameState readState(String json) {
        try {
            return objectMapper.readValue(json, GameState.class);
        } catch (JacksonException error) {
            throw new IllegalStateException("Persisted game state is invalid", error);
        }
    }

    private record ChallengeRef(Long persistedGameId, String status) {}
    private record MatchRef(long matchId, long roomId) {}
    private record LockedMatch(long matchId, long roomId, String stateJson, long stateVersion, long lastEventSeq) {}
    private record StoredCommand(byte[] requestHash, String replyJson) {}
}
