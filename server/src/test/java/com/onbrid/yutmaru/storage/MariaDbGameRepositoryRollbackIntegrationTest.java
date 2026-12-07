package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.Team;
import com.onbrid.yutmaru.api.GameCommandConflictException;
import com.onbrid.yutmaru.api.GameService;
import com.onbrid.yutmaru.api.LobbyJoinConflictException;
import com.onbrid.yutmaru.game.BoardEngine;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.flywaydb.core.Flyway;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

/** Exercises transaction rollback against the same MariaDB major/minor used by RDS. */
@Testcontainers(disabledWithoutDocker = true)
class MariaDbGameRepositoryRollbackIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_test")
            .withUsername("yutmaru_test")
            .withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");

    private static final ObjectMapper JSON = JsonMapper.builder()
            .findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    @BeforeAll
    static void migrateV1() {
        Flyway.configure()
                .dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void thirdStackEventInsertFailureRollsBackEveryGameProjectionAndCommandRow() {
        DriverManagerDataSource physicalDataSource = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        AtomicInteger eventInsertAttempts = new AtomicInteger();
        List<String> eventTypes = new CopyOnWriteArrayList<>();
        DataSource failureInjectingDataSource = injectFailureOnThirdEventInsert(
                physicalDataSource, eventInsertAttempts, eventTypes);
        JdbcTemplate jdbc = new JdbcTemplate(failureInjectingDataSource);
        MariaDbGameRepository repository = new MariaDbGameRepository(jdbc, JSON,
                new DataSourceTransactionManager(failureInjectingDataSource));

        GameState initial = gameBeforeMove();
        repository.save(initial);
        DatabaseSnapshot before = snapshot(jdbc, initial.id);
        byte[] commandId = "rollback-stack-event".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        assertThrows(DataAccessException.class, () -> repository.executeCommand(initial.id, commandId,
                new byte[32], 0, "MOVE", "T1-P1:2", () -> {
                    GameState changed = repository.findById(initial.id);
                    changed.version = 1;
                    changed.status = "FINISHED";
                    changed.nextRank = 2;
                    changed.teams.get(0).rank = 1;
                    changed.teams.get(0).captureCount = 1;
                    changed.teams.get(0).capturedPieces = 1;
                    changed.teams.get(0).stackCount = 1;
                    for (int pieceIndex = 0; pieceIndex < 2; pieceIndex++) {
                        Piece piece = changed.teams.get(0).pieces.get(pieceIndex);
                        piece.position = 2;
                        piece.trail.addAll(List.of(1, 2));
                    }
                    Piece captured = changed.teams.get(1).pieces.get(0);
                    captured.position = -1;
                    captured.trail.clear();
                    repository.save(changed);
                    return Map.of("gameId", changed.id, "version", changed.version, "status", changed.status);
                }));

        assertEquals(3, eventInsertAttempts.get(), "MOVE and CAPTURE inserts must succeed before STACK fails");
        assertEquals(List.of("MOVE", "CAPTURE", "STACK"), eventTypes,
                "the injected third event failure must target STACK");
        assertEquals(before, snapshot(jdbc, initial.id),
                "all relational projections, command reply, events and sequence must match the pre-command snapshot");
    }

    @Test
    void successfulCommandsReplayFromEventsAndV1ConstraintsRejectDuplicateOrInvalidRows() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = new MariaDbGameRepository(jdbc, JSON,
                new DataSourceTransactionManager(jdbc.getDataSource()));
        GameState initial = gameBeforeMove();
        initial.id = UUID.randomUUID().toString();
        repository.save(initial);

        byte[] firstCommandId = "c10-command-one".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] secondCommandId = "c10-command-two".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] firstHash = new byte[32];
        byte[] secondHash = new byte[32];
        java.util.Arrays.fill(firstHash, (byte) 1);
        java.util.Arrays.fill(secondHash, (byte) 2);
        Object firstReply = repository.executeCommand(initial.id, firstCommandId, firstHash, 0,
                "SELECT", "first", () -> advanceVersion(repository, initial.id, "reply-one"));
        Object secondReply = repository.executeCommand(initial.id, secondCommandId, secondHash, 1,
                "SELECT", "second", () -> advanceVersion(repository, initial.id, "reply-two"));

        Long matchId = jdbc.queryForObject("SELECT id FROM game_match WHERE JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.id')) = ?",
                Long.class, initial.id);
        assertNotNull(matchId);
        String persistedState = jdbc.queryForObject("SELECT CAST(state_json AS CHAR) FROM game_match WHERE id = ?",
                String.class, matchId);
        Long persistedVersion = jdbc.queryForObject("SELECT state_version FROM game_match WHERE id = ?",
                Long.class, matchId);
        Long lastEventSeq = jdbc.queryForObject("SELECT last_event_seq FROM game_match WHERE id = ?",
                Long.class, matchId);
        List<Map<String, Object>> events = jdbc.queryForList(
                "SELECT seq_no, command_id, CAST(body_json AS CHAR) AS body_json FROM match_event "
                        + "WHERE match_id = ? ORDER BY seq_no", matchId);
        assertEquals(2, events.size());
        assertEquals(2L, lastEventSeq);

        JsonNode replayed = null;
        for (int i = 0; i < events.size(); i++) {
            Map<String, Object> event = events.get(i);
            JsonNode body = JSON.readTree((String) event.get("body_json"));
            assertEquals((long) i + 1, ((Number) event.get("seq_no")).longValue());
            byte[] expectedCommandId = i == 0 ? firstCommandId : secondCommandId;
            assertTrue(java.util.Arrays.equals(expectedCommandId, (byte[]) event.get("command_id")),
                    "ordered event must refer to its originating command");
            assertEquals((long) i + 1, body.path("versionAfter").asLong());
            JsonNode eventState = body.path("stateAfter");
            assertFalse(eventState.isMissingNode());
            assertEquals((long) i + 1, eventState.path("version").asLong());
            replayed = eventState;
        }
        assertEquals(JSON.readTree(persistedState), replayed,
                "last event stateAfter must equal the durable game snapshot");
        assertEquals(persistedVersion.longValue(), replayed.path("version").asLong());
        assertEquals(2L, persistedVersion.longValue());

        String beforeReplayState = persistedState;
        long beforeReplayLastEventSeq = lastEventSeq;
        Object replayedReply = repository.executeCommand(initial.id, firstCommandId, firstHash, 0,
                "SELECT", "first", () -> { throw new AssertionError("duplicate command must not execute"); });
        assertEquals(JSON.readTree(JSON.writeValueAsString(firstReply)), JSON.readTree(JSON.writeValueAsString(replayedReply)));
        assertEquals(beforeReplayState, jdbc.queryForObject(
                "SELECT CAST(state_json AS CHAR) FROM game_match WHERE id = ?", String.class, matchId));
        assertEquals(beforeReplayLastEventSeq, jdbc.queryForObject(
                "SELECT last_event_seq FROM game_match WHERE id = ?", Long.class, matchId));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM match_event WHERE match_id = ?", Integer.class, matchId));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM match_command WHERE match_id = ?", Integer.class, matchId));
        assertEquals("reply-two", JSON.readTree(JSON.writeValueAsString(secondReply)).path("reply").asString());

        Long userOne = insertUser(jdbc, "C10 identity owner one");
        Long userTwo = insertUser(jdbc, "C10 identity owner two");
        byte[] subject = "c10-duplicate-subject".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        jdbc.update("INSERT INTO login_identity (provider, subject_key, user_id) VALUES ('GOOGLE', ?, ?)", subject, userOne);
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO login_identity (provider, subject_key, user_id) VALUES ('GOOGLE', ?, ?)", subject, userTwo));

        byte[] alternateHash = new byte[32];
        java.util.Arrays.fill(alternateHash, (byte) 3);
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO match_command (match_id, command_id, request_hash, version_after, reply_json) "
                        + "VALUES (?, ?, ?, 99, '{}')", matchId, firstCommandId, alternateHash),
                "same (match_id, command_id) with distinct version isolates the command primary key");

        Integer playerNo = jdbc.queryForObject("SELECT player_no FROM match_player WHERE match_id = ? ORDER BY player_no LIMIT 1",
                Integer.class, matchId);
        assertNotNull(playerNo);
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO match_event (match_id, seq_no, command_id, turn_no, turn_owner, acted_by, event_type, body_json, occurred_at) "
                        + "VALUES (?, 1, ?, 1, ?, ?, 'DUPLICATE', '{}', CURRENT_TIMESTAMP(6))",
                matchId, firstCommandId, playerNo, playerNo));
        Map<String, Object> pieceBeforeInvalidUpdate = jdbc.queryForMap(
                "SELECT location, node_no, CAST(route_json AS CHAR) AS route_json FROM match_piece "
                        + "WHERE match_id = ? AND team_no = 1 AND piece_no = 1", matchId);
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE match_piece SET location = 'BOARD', node_no = NULL "
                        + "WHERE match_id = ? AND team_no = 1 AND piece_no = 1", matchId));
        assertEquals(pieceBeforeInvalidUpdate, jdbc.queryForMap(
                "SELECT location, node_no, CAST(route_json AS CHAR) AS route_json FROM match_piece "
                        + "WHERE match_id = ? AND team_no = 1 AND piece_no = 1", matchId),
                "failed invalid location/node update must preserve the original piece row");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM match_event WHERE match_id = ?", Integer.class, matchId),
                "failed duplicate event insert must leave event history unchanged");
    }

    @Test
    void tournamentChallengeRetryKeepsUuidAndNumericIdAndDoesNotReuseAnotherChallengeGame() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = repository(jdbc.getDataSource());
        UUID tournamentId = UUID.randomUUID();
        UUID challengerId = UUID.randomUUID();
        UUID opponentId = UUID.randomUUID();
        UUID challengeId = UUID.randomUUID();
        UUID otherChallengeId = UUID.randomUUID();
        insertAcceptedChallenge(jdbc, tournamentId, challengerId, opponentId, challengeId);
        insertChallengeRow(jdbc, tournamentId, challengerId, opponentId, otherChallengeId);

        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();
        GameRepository.TournamentGame created = repository.createOrGetTournamentGame(challengeId, requested);
        GameState retryRequest = gameBeforeMove();
        retryRequest.id = UUID.randomUUID().toString();
        GameRepository.TournamentGame retried = repository.createOrGetTournamentGame(challengeId, retryRequest);

        assertEquals(created.identity(), retried.identity());
        assertEquals(requested.id, retried.game().id);
        assertEquals(created.identity(), repository.findTournamentGameIdentityByPublicId(requested.id));
        assertEquals(created.identity(), repository.findTournamentGameIdentityByPersistedId(
                created.identity().persistedGameId()));
        assertEquals(created.identity().persistedGameId(), jdbc.queryForObject(
                "SELECT game_id FROM tournament_game_identity WHERE challenge_id = ?", Long.class, challengeId.toString()));
        assertEquals(created.identity().persistedGameId(), jdbc.queryForObject(
                "SELECT game_id FROM tournament_challenge WHERE id = ?", Long.class, challengeId.toString()));
        assertEquals(created.identity().publicGameId(), jdbc.queryForObject(
                "SELECT public_id FROM game_match WHERE id = ?", String.class, created.identity().persistedGameId()));

        GameState otherChallengeRequest = gameBeforeMove();
        otherChallengeRequest.id = requested.id;
        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentGame(otherChallengeId, otherChallengeRequest));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_game_identity WHERE challenge_id = ?",
                Integer.class, challengeId.toString()), "the current challenge must have exactly one identity");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id = ?", Integer.class, requested.id));
    }

    @Test
    void bracketGameIdentityPersistsReloadsAndRetryRequiresTheSameInitialSnapshot() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository first = repository(jdbc.getDataSource());
        UUID bracketMatchId = insertBracketMatch(jdbc);
        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();

        GameRepository.TournamentBracketGame created = first.createOrGetTournamentBracketGame(bracketMatchId, requested);
        GameState changed = first.mutateTournamentBracketGame(bracketMatchId, requested.id, game -> {
            game.version++;
            game.activeParticipant = "Updated after play started";
            return game;
        });
        MariaDbGameRepository reloaded = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        GameRepository.TournamentBracketGame retried = reloaded.createOrGetTournamentBracketGame(bracketMatchId, requested);

        assertEquals(created.identity(), retried.identity());
        assertEquals(changed.version, retried.game().version);
        assertEquals(created.identity(), reloaded.findTournamentBracketGameIdentityByMatchId(bracketMatchId));
        assertEquals(created.identity(), reloaded.findTournamentBracketGameIdentityByPublicId(requested.id));
        assertEquals(created.identity(), reloaded.findTournamentBracketGameIdentityByPersistedId(
                created.identity().persistedGameId()));
        assertEquals(created.identity().persistedGameId(), jdbc.queryForObject(
                "SELECT game_id FROM tournament_bracket_game_identity WHERE bracket_match_id = ?", Long.class,
                bracketMatchId.toString()));
        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT status FROM tournament_bracket_match WHERE id = ?", String.class, bracketMatchId.toString()));

        GameState changedSnapshot = gameBeforeMove();
        changedSnapshot.id = requested.id;
        changedSnapshot.activeParticipant = "Not the original snapshot";
        assertThrows(IllegalStateException.class,
                () -> reloaded.createOrGetTournamentBracketGame(bracketMatchId, changedSnapshot));
        GameState alternatePublicId = gameBeforeMove();
        alternatePublicId.id = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class,
                () -> reloaded.createOrGetTournamentBracketGame(bracketMatchId, alternatePublicId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id = ?",
                Integer.class, bracketMatchId.toString()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id = ?",
                Integer.class, requested.id));
    }

    @Test
    void bracketCreationRejectsPublicIdOwnedByRoundOneAndPreservesItsGameAndIdentity() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = repository(jdbc.getDataSource());
        UUID tournamentId = UUID.randomUUID();
        UUID challengerId = UUID.randomUUID();
        UUID opponentId = UUID.randomUUID();
        UUID challengeId = UUID.randomUUID();
        insertAcceptedChallenge(jdbc, tournamentId, challengerId, opponentId, challengeId);
        GameState roundOneGame = gameBeforeMove();
        roundOneGame.id = UUID.randomUUID().toString();
        GameRepository.TournamentGame roundOne = repository.createOrGetTournamentGame(challengeId, roundOneGame);
        DatabaseSnapshot before = snapshot(jdbc, roundOneGame.id);
        UUID bracketMatchId = insertBracketMatch(jdbc);
        GameState bracketRequest = gameBeforeMove();
        bracketRequest.id = roundOneGame.id;

        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentBracketGame(bracketMatchId, bracketRequest));

        assertEquals(before, snapshot(jdbc, roundOneGame.id));
        assertEquals(roundOne.identity(), repository.findTournamentGameIdentityByPublicId(roundOneGame.id));
        assertEquals(roundOne.identity(), repository.findTournamentGameIdentityByPersistedId(
                roundOne.identity().persistedGameId()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id = ?",
                Integer.class, roundOneGame.id));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id = ?",
                Integer.class, bracketMatchId.toString()));
        assertEquals("SCHEDULED", jdbc.queryForObject(
                "SELECT status FROM tournament_bracket_match WHERE id = ?", String.class, bracketMatchId.toString()));
        assertEquals(null, repository.findTournamentBracketGameIdentityByMatchId(bracketMatchId));
        assertEquals(null, repository.findTournamentBracketGameIdentityByPublicId(roundOneGame.id));
    }

    @Test
    void bracketMutationCallbackFailureRollsBackLatestStateAndAllGameMetadata() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = repository(jdbc.getDataSource());
        UUID bracketMatchId = insertBracketMatch(jdbc);
        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();
        GameRepository.TournamentBracketGame created = repository.createOrGetTournamentBracketGame(bracketMatchId, requested);

        GameState latest = repository.mutateTournamentBracketGame(bracketMatchId, requested.id, current -> {
            current.version = 4;
            current.status = "PLAYING";
            current.activeParticipant = "Latest persisted participant";
            current.teams.get(0).captureCount = 2;
            current.teams.get(0).pieces.get(0).position = 5;
            current.teams.get(0).pieces.get(0).trail.addAll(List.of(1, 3, 5));
            return current;
        });
        DatabaseSnapshot before = snapshot(jdbc, requested.id);
        List<Map<String, Object>> bracketBefore = bracketMutationMetadata(jdbc, bracketMatchId);

        assertThrows(IllegalStateException.class, () -> repository.mutateTournamentBracketGame(
                bracketMatchId, requested.id, current -> {
                    current.version = 99;
                    current.status = "FINISHED";
                    current.activeParticipant = "Failed callback mutation";
                    current.teams.get(0).captureCount = 99;
                    current.teams.get(0).pieces.get(0).position = 20;
                    current.teams.get(0).pieces.get(0).trail.clear();
                    throw new IllegalStateException("Injected callback failure");
                }));

        assertEquals(before, snapshot(jdbc, requested.id),
                "state, room metadata, team counters and piece positions/routes must stay at the latest committed values");
        assertEquals(bracketBefore, bracketMutationMetadata(jdbc, bracketMatchId),
                "bracket link and persisted initial identity snapshot must remain unchanged");
        GameRepository.TournamentBracketGameIdentity identity = created.identity();
        assertEquals(identity, repository.findTournamentBracketGameIdentityByMatchId(bracketMatchId));
        assertEquals(identity, repository.findTournamentBracketGameIdentityByPublicId(requested.id));
        assertEquals(latest.version, repository.findById(requested.id).version);
    }

    private static List<Map<String, Object>> bracketMutationMetadata(JdbcTemplate jdbc, UUID bracketMatchId) {
        return jdbc.queryForList("SELECT tbm.id, tbm.status, tbm.public_game_id, tbm.game_id, tbm.version_no, "
                        + "tgi.initial_snapshot_json FROM tournament_bracket_match tbm "
                        + "LEFT JOIN tournament_bracket_game_identity tgi ON tgi.bracket_match_id = tbm.id WHERE tbm.id = ?",
                bracketMatchId.toString());
    }

    @Test
    void bracketGameCreationRollsBackGameAndLinkWhenIdentityInsertFails() {
        DriverManagerDataSource physical = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        JdbcTemplate setup = new JdbcTemplate(physical);
        UUID bracketMatchId = insertBracketMatch(setup);
        AtomicInteger attempts = new AtomicInteger();
        DataSource failing = injectFailureOnBracketIdentityInsert(physical, attempts);
        MariaDbGameRepository repository = repository(failing);
        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();

        assertThrows(DataAccessException.class,
                () -> repository.createOrGetTournamentBracketGame(bracketMatchId, requested));

        assertEquals(1, attempts.get());
        assertEquals(0, setup.queryForObject("SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id = ?",
                Integer.class, bracketMatchId.toString()));
        assertEquals(0, setup.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id = ?",
                Integer.class, requested.id));
        assertEquals("SCHEDULED", setup.queryForObject(
                "SELECT status FROM tournament_bracket_match WHERE id = ?", String.class, bracketMatchId.toString()));
    }

    @Test
    void concurrentBracketGameCreationAcrossRepositoriesCreatesOneGameAndMapping() throws Exception {
        DriverManagerDataSource physical = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(physical);
        UUID bracketMatchId = insertBracketMatch(jdbc);
        MariaDbGameRepository firstRepository = repository(physical);
        MariaDbGameRepository secondRepository = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        GameState firstRequest = gameBeforeMove();
        firstRequest.id = UUID.randomUUID().toString();
        GameState secondRequest = gameBeforeMove();
        secondRequest.id = firstRequest.id;
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<GameRepository.TournamentBracketGame> first = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return firstRepository.createOrGetTournamentBracketGame(bracketMatchId, firstRequest);
            });
            Future<GameRepository.TournamentBracketGame> second = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return secondRepository.createOrGetTournamentBracketGame(bracketMatchId, secondRequest);
            });
            GameRepository.TournamentBracketGame firstResult = first.get(20, TimeUnit.SECONDS);
            GameRepository.TournamentBracketGame secondResult = second.get(20, TimeUnit.SECONDS);
            assertEquals(firstResult.identity(), secondResult.identity());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id = ?",
                    Integer.class, bracketMatchId.toString()));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id = ?",
                    Integer.class, firstRequest.id));
            assertEquals(firstResult.identity(), secondRepository.findTournamentBracketGameIdentityByMatchId(bracketMatchId));
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void bracketGameDatabaseConstraintsRejectMismatchedGameIdentityPair() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = repository(jdbc.getDataSource());
        UUID bracketMatchId = insertBracketMatch(jdbc);
        GameState first = gameBeforeMove();
        first.id = UUID.randomUUID().toString();
        GameState second = gameBeforeMove();
        second.id = UUID.randomUUID().toString();
        GameRepository.TournamentBracketGame firstCreated = repository.createOrGetTournamentBracketGame(
                insertBracketMatch(jdbc), first);
        GameRepository.TournamentBracketGame secondCreated = repository.createOrGetTournamentBracketGame(
                insertBracketMatch(jdbc), second);

        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE tournament_bracket_match SET public_game_id = ?, game_id = ? WHERE id = ?",
                firstCreated.identity().publicGameId(), secondCreated.identity().persistedGameId(), bracketMatchId.toString()));
        assertEquals("SCHEDULED", jdbc.queryForObject(
                "SELECT status FROM tournament_bracket_match WHERE id = ?", String.class, bracketMatchId.toString()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id = ?",
                Integer.class, bracketMatchId.toString()));
    }

    @Test
    void finishedBracketSnapshotReadsDurableIdentityVersionAndEndTimeAfterRepositoryReload() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository first = repository(jdbc.getDataSource());
        UUID bracketMatchId = insertBracketMatch(jdbc);
        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();
        GameRepository.TournamentBracketGame created = first.createOrGetTournamentBracketGame(bracketMatchId, requested);
        GameState finished = first.mutateTournamentBracketGame(bracketMatchId, requested.id, game -> {
            game.status = "FINISHED";
            game.version = 3;
            game.teams.get(0).rank = 1;
            game.teams.get(1).rank = 2;
            return game;
        });
        MariaDbGameRepository reloaded = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));

        GameRepository.TournamentBracketGameSnapshot snapshot = reloaded
                .findFinishedTournamentBracketGameSnapshot(bracketMatchId, requested.id);
        java.time.LocalDateTime endedAt = jdbc.queryForObject(
                "SELECT ended_at FROM game_match WHERE id = ?", java.time.LocalDateTime.class,
                created.identity().persistedGameId());
        assertEquals(created.identity(), snapshot.identity());
        assertEquals(finished.version, snapshot.persistedVersion());
        assertEquals("FINISHED", snapshot.game().status);
        assertEquals(finished.version, snapshot.game().version);
        assertNotNull(snapshot.endedAt());
        assertEquals(endedAt.toInstant(java.time.ZoneOffset.UTC), snapshot.endedAt());
        assertEquals(created.identity(), reloaded.findTournamentBracketGameIdentityByPersistedId(
                created.identity().persistedGameId()));
    }

    @Test
    void finishedBracketSnapshotRejectsIdentityStateStatusVersionAndMissingEndTime() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = repository(jdbc.getDataSource());

        UUID identityMatchId = insertBracketMatch(jdbc);
        GameState identityGame = gameBeforeMove();
        identityGame.id = UUID.randomUUID().toString();
        repository.createOrGetTournamentBracketGame(identityMatchId, identityGame);
        assertSnapshotFailure(repository, UUID.randomUUID(), identityGame.id,
                GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH);
        assertSnapshotFailure(repository, identityMatchId, UUID.randomUUID().toString(),
                GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH);

        UUID corruptStateMatchId = insertBracketMatch(jdbc);
        GameState corruptStateGame = createFinishedBracketGame(repository, corruptStateMatchId);
        Long corruptStateGameId = repository.findTournamentBracketGameIdentityByMatchId(corruptStateMatchId)
                .persistedGameId();
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET SESSION check_constraint_checks=OFF");
            }
            try (var statement = connection.prepareStatement(
                    "UPDATE game_match SET state_json=JSON_SET(state_json, '$.id', ?) WHERE id=?")) {
                statement.setString(1, UUID.randomUUID().toString());
                statement.setLong(2, corruptStateGameId);
                statement.executeUpdate();
            }
            try (var statement = connection.createStatement()) {
                statement.execute("SET SESSION check_constraint_checks=ON");
            }
            return null;
        });
        assertSnapshotFailure(repository, corruptStateMatchId, corruptStateGame.id,
                GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH);

        UUID unfinishedMatchId = insertBracketMatch(jdbc);
        GameState unfinished = gameBeforeMove();
        unfinished.id = UUID.randomUUID().toString();
        repository.createOrGetTournamentBracketGame(unfinishedMatchId, unfinished);
        Long unfinishedGameId = repository.findTournamentBracketGameIdentityByMatchId(unfinishedMatchId)
                .persistedGameId();
        jdbc.update("UPDATE game_match SET status='ACTIVE', state_json=JSON_SET(state_json, '$.status', 'ACTIVE'), "
                        + "ended_at=NULL WHERE id=?", unfinishedGameId);
        assertSnapshotFailure(repository, unfinishedMatchId, unfinished.id,
                GameRepository.TournamentGameSnapshotFailure.GAME_NOT_FINISHED);

        UUID statusMatchId = insertBracketMatch(jdbc);
        GameState statusGame = createFinishedBracketGame(repository, statusMatchId);
        Long statusGameId = repository.findTournamentBracketGameIdentityByMatchId(statusMatchId).persistedGameId();
        jdbc.update("UPDATE game_match SET status='ACTIVE', ended_at=NULL WHERE id=?", statusGameId);
        assertSnapshotFailure(repository, statusMatchId, statusGame.id,
                GameRepository.TournamentGameSnapshotFailure.STATUS_MISMATCH);

        UUID versionMatchId = insertBracketMatch(jdbc);
        GameState versionGame = createFinishedBracketGame(repository, versionMatchId);
        Long versionGameId = repository.findTournamentBracketGameIdentityByMatchId(versionMatchId).persistedGameId();
        jdbc.update("UPDATE game_match SET state_version=state_version+1 WHERE id=?", versionGameId);
        assertSnapshotFailure(repository, versionMatchId, versionGame.id,
                GameRepository.TournamentGameSnapshotFailure.VERSION_MISMATCH);

        UUID endedMatchId = insertBracketMatch(jdbc);
        GameState endedGame = createFinishedBracketGame(repository, endedMatchId);
        Long endedGameId = repository.findTournamentBracketGameIdentityByMatchId(endedMatchId).persistedGameId();
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET SESSION check_constraint_checks=OFF");
            }
            try (var statement = connection.prepareStatement("UPDATE game_match SET ended_at=NULL WHERE id=?")) {
                statement.setLong(1, endedGameId);
                statement.executeUpdate();
            }
            try (var statement = connection.createStatement()) {
                statement.execute("SET SESSION check_constraint_checks=ON");
            }
            return null;
        });
        assertSnapshotFailure(repository, endedMatchId, endedGame.id,
                GameRepository.TournamentGameSnapshotFailure.MISSING_ENDED_AT);
    }

    private static GameState createFinishedBracketGame(MariaDbGameRepository repository, UUID bracketMatchId) {
        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();
        repository.createOrGetTournamentBracketGame(bracketMatchId, requested);
        return repository.mutateTournamentBracketGame(bracketMatchId, requested.id, game -> {
            game.status = "FINISHED";
            game.version = 1;
            game.teams.get(0).rank = 1;
            game.teams.get(1).rank = 2;
            return game;
        });
    }

    private static void assertSnapshotFailure(MariaDbGameRepository repository, UUID bracketMatchId,
            String publicGameId, GameRepository.TournamentGameSnapshotFailure expected) {
        GameRepository.TournamentGameSnapshotException error = assertThrows(
                GameRepository.TournamentGameSnapshotException.class,
                () -> repository.findFinishedTournamentBracketGameSnapshot(bracketMatchId, publicGameId));
        assertEquals(expected, error.failure());
    }

    private static UUID insertBracketMatch(JdbcTemplate jdbc) {
        String tournamentId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,organizer_token_hash,game_rules_json) "
                        + "VALUES (?, 'storage test', 2, 'IMMEDIATE', 'REGISTRATION_CLOSED', ?, '{}')",
                tournamentId, "0".repeat(64));
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?, 2, 'FINAL', 'ACTIVE', 1)", tournamentId);
        UUID matchId = UUID.randomUUID();
        jdbc.update("INSERT INTO tournament_bracket_match "
                        + "(id,tournament_id,round_no,match_order,status,created_at) "
                        + "VALUES (?, ?, 2, 1, 'SCHEDULED', CURRENT_TIMESTAMP(6))",
                matchId.toString(), tournamentId);
        return matchId;
    }

    private static DataSource injectFailureOnBracketIdentityInsert(DataSource delegate, AtomicInteger attempts) {
        return proxy(DataSource.class, delegate, (dataSource, method, args) -> {
            Object result = invoke(dataSource, method, args);
            if (!method.getName().equals("getConnection") || !(result instanceof Connection connection)) return result;
            return proxy(Connection.class, connection, (rawConnection, connectionMethod, connectionArgs) -> {
                Object statement = invoke(rawConnection, connectionMethod, connectionArgs);
                if (!connectionMethod.getName().equals("prepareStatement") || !(statement instanceof PreparedStatement prepared)) return statement;
                String sql = (String) connectionArgs[0];
                if (!sql.stripLeading().regionMatches(true, 0, "INSERT INTO tournament_bracket_game_identity", 0,
                        "INSERT INTO tournament_bracket_game_identity".length())) return prepared;
                return proxy(PreparedStatement.class, prepared, (rawStatement, statementMethod, statementArgs) -> {
                    if (statementMethod.getName().equals("executeUpdate")) {
                        attempts.incrementAndGet();
                        throw new SQLException("Injected bracket identity insert failure", "45000", 9002);
                    }
                    return invoke(rawStatement, statementMethod, statementArgs);
                });
            });
        });
    }

    @Test
    void concurrentTournamentAdmissionsAcrossRepositoriesClaimFixedSeatExactlyOnce() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository firstRepository = repository(jdbc.getDataSource());
        MariaDbGameRepository secondRepository = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        UUID tournamentId = UUID.randomUUID();
        UUID challengerId = UUID.randomUUID();
        UUID opponentId = UUID.randomUUID();
        UUID challengeId = UUID.randomUUID();
        insertAcceptedChallenge(jdbc, tournamentId, challengerId, opponentId, challengeId);

        GameState game = gameBeforeMove();
        game.id = UUID.randomUUID().toString();
        game.status = "PLAYING";
        game.teams.get(0).participants = List.of("A");
        game.teams.get(1).participants = List.of("B");
        game.teams.get(0).participantCapacity = 1;
        game.teams.get(1).participantCapacity = 1;
        game.deviceRoster = new ArrayList<>();
        firstRepository.createOrGetTournamentGame(challengeId, game);
        GameService firstService = new GameService(firstRepository);
        GameService secondService = new GameService(secondRepository);
        String deviceOne = UUID.randomUUID().toString();
        String deviceTwo = UUID.randomUUID().toString();
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = workers.submit(() -> attemptTournamentSeat(
                    start, firstService, game.id, deviceOne));
            Future<Boolean> second = workers.submit(() -> attemptTournamentSeat(
                    start, secondService, game.id, deviceTwo));
            boolean firstWon = first.get(15, TimeUnit.SECONDS);
            boolean secondWon = second.get(15, TimeUnit.SECONDS);

            assertEquals(1, (firstWon ? 1 : 0) + (secondWon ? 1 : 0));
            GameState persisted = firstRepository.findById(game.id);
            assertEquals(1, persisted.deviceRoster.size(), "only one device may own the fixed T1 seat");
            assertEquals("T1", persisted.deviceRoster.get(0).teamId);
            assertEquals(0, persisted.deviceRoster.get(0).participantIndex);
            assertTrue(List.of(deviceOne, deviceTwo).contains(persisted.deviceRoster.get(0).deviceId));
            assertFalse(persisted.deviceRoster.stream().anyMatch(device -> "T2".equals(device.teamId)),
                    "the opponent's fixed seat must remain unassigned");
            GameState freshFromSecondConnection = secondRepository.findById(game.id);
            assertEquals(1, freshFromSecondConnection.deviceRoster.size(),
                    "the committed winner must be visible to the other repository instance");
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static boolean attemptTournamentSeat(java.util.concurrent.CyclicBarrier start,
            GameService service, String gameId, String deviceId) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            service.joinTournamentParticipant(gameId, deviceId, "T1", "A");
            return true;
        } catch (LobbyJoinConflictException expected) {
            return false;
        }
    }

    @Test
    void createOrGetTournamentGameRejectsDeclinedChallengeWithoutExistingMapping() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        MariaDbGameRepository repository = repository(jdbc.getDataSource());
        UUID tournamentId = UUID.randomUUID();
        UUID challengerId = UUID.randomUUID();
        UUID opponentId = UUID.randomUUID();
        UUID challengeId = UUID.randomUUID();
        insertAcceptedChallenge(jdbc, tournamentId, challengerId, opponentId, challengeId);
        jdbc.update("UPDATE tournament_challenge SET status = 'DECLINED' WHERE id = ?", challengeId.toString());
        Integer roomsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM room", Integer.class);

        GameState requested = gameBeforeMove();
        requested.id = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class,
                () -> repository.createOrGetTournamentGame(challengeId, requested));

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_game_identity WHERE challenge_id = ?",
                Integer.class, challengeId.toString()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id = ?",
                Integer.class, requested.id));
        assertEquals(roomsBefore, jdbc.queryForObject("SELECT COUNT(*) FROM room", Integer.class));
        assertEquals(null, jdbc.queryForObject("SELECT game_id FROM tournament_challenge WHERE id = ?",
                Long.class, challengeId.toString()));
    }

    private static void insertAcceptedChallenge(JdbcTemplate jdbc, UUID tournamentId,
            UUID challengerId, UUID opponentId, UUID challengeId) {
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,organizer_token_hash,game_rules_json) "
                + "VALUES (?, 'Test tournament', 2, 'IMMEDIATE', 'REGISTRATION_CLOSED', ?, JSON_OBJECT())",
                tournamentId.toString(), "a".repeat(64));
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name, "
                        + "participant_token_hash,status,applied_at) VALUES (?, ?, 1, 'A', ?, 'CONFIRMED', CURRENT_TIMESTAMP(6)), "
                        + "(?, ?, 2, 'B', ?, 'CONFIRMED', CURRENT_TIMESTAMP(6))",
                challengerId.toString(), tournamentId.toString(), "b".repeat(64),
                opponentId.toString(), tournamentId.toString(), "c".repeat(64));
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers,started_at) "
                + "VALUES (?, 1, 'RANDOM_LEAGUE', 'ACTIVE', 2, CURRENT_TIMESTAMP(6))", tournamentId.toString());
        jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,status) "
                        + "VALUES (?, 1, ?, 'WAITING'), (?, 1, ?, 'WAITING')",
                tournamentId.toString(), challengerId.toString(), tournamentId.toString(), opponentId.toString());
        jdbc.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id, "
                        + "opponent_registration_id,status,created_at,expires_at,responded_at) "
                        + "VALUES (?, ?, 1, ?, ?, 'ACCEPTED', CURRENT_TIMESTAMP(6), "
                        + "DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 10 MINUTE), CURRENT_TIMESTAMP(6))",
                challengeId.toString(), tournamentId.toString(), challengerId.toString(), opponentId.toString());
    }

    private static void insertChallengeRow(JdbcTemplate jdbc, UUID tournamentId,
            UUID challengerId, UUID opponentId, UUID challengeId) {
        jdbc.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id, "
                        + "opponent_registration_id,status,created_at,expires_at,responded_at) "
                        + "VALUES (?, ?, 1, ?, ?, 'ACCEPTED', CURRENT_TIMESTAMP(6), "
                        + "DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 10 MINUTE), CURRENT_TIMESTAMP(6))",
                challengeId.toString(), tournamentId.toString(), challengerId.toString(), opponentId.toString());
    }

    @Test
    void concurrentSameIdempotencyKeySerializesAndReplaysTheCommittedReply() throws Exception {
        ConcurrentCommandFixture fixture = concurrentCommandFixture();
        CountDownLatch firstSavedAndHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondLockQueryReached = new CountDownLatch(1);
        CountDownLatch secondLockQueryReturned = new CountDownLatch(1);
        AtomicReference<Thread> secondThread = new AtomicReference<>();
        DataSource observedDataSource = observeSecondMatchLockQuery(
                fixture.physicalDataSource(), secondThread, secondLockQueryReached, secondLockQueryReturned);
        MariaDbGameRepository repository = repository(observedDataSource);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        AtomicInteger actionCount = new AtomicInteger();
        Future<Object> first = null;
        Future<Object> second = null;
        try {
            first = workers.submit(() -> repository.executeCommand(fixture.game().id, fixture.commandId(),
                    fixture.requestHash(), 0, "SELECT", "same", () -> {
                        actionCount.incrementAndGet();
                        Object reply = advanceVersion(repository, fixture.game().id, "committed-reply");
                        firstSavedAndHoldingLock.countDown();
                        await(releaseFirst, "release first same-key transaction");
                        return reply;
                    }));
            assertTrue(firstSavedAndHoldingLock.await(10, TimeUnit.SECONDS),
                    "first transaction must save its state while holding the game row lock");
            second = workers.submit(() -> {
                secondThread.set(Thread.currentThread());
                return repository.executeCommand(fixture.game().id, fixture.commandId(),
                    fixture.requestHash(), 0, "SELECT", "same", () -> {
                        actionCount.incrementAndGet();
                        throw new AssertionError("same idempotency key must replay without running the action");
                    });
            });
            assertTrue(secondLockQueryReached.await(10, TimeUnit.SECONDS),
                    "second request must execute the real game-row lock query");
            assertFalse(secondLockQueryReturned.await(500, TimeUnit.MILLISECONDS),
                    "second lock query must not return while the first transaction holds the row");
            assertFalse(second.isDone(), "second request must remain blocked while first transaction owns the row lock");
            assertEquals(1, actionCount.get(), "second command action must not run before the first commits");

            releaseFirst.countDown();
            assertTrue(secondLockQueryReturned.await(10, TimeUnit.SECONDS),
                    "second lock query must return after the first transaction releases the row");
            Object firstReply = first.get(10, TimeUnit.SECONDS);
            Object replayedReply = second.get(10, TimeUnit.SECONDS);
            assertEquals(JSON.readTree(JSON.writeValueAsString(firstReply)),
                    JSON.readTree(JSON.writeValueAsString(replayedReply)), "replay must return the exact committed reply");
            assertEquals(1, actionCount.get());
            assertCommandCommitCounts(fixture.physicalDataSource(), fixture.game().id, 1, 1, 1);
        } finally {
            releaseFirst.countDown();
            awaitFuture(first);
            awaitFuture(second);
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS), "worker threads must terminate");
        }
    }

    @Test
    void concurrentDifferentKeysWithSameExpectedVersionRejectsTheSecondAfterLockWait() throws Exception {
        ConcurrentCommandFixture fixture = concurrentCommandFixture();
        byte[] secondCommandId = "c11-different-command".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] secondHash = new byte[32];
        java.util.Arrays.fill(secondHash, (byte) 9);
        CountDownLatch firstSavedAndHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondLockQueryReached = new CountDownLatch(1);
        CountDownLatch secondLockQueryReturned = new CountDownLatch(1);
        AtomicReference<Thread> secondThread = new AtomicReference<>();
        DataSource observedDataSource = observeSecondMatchLockQuery(
                fixture.physicalDataSource(), secondThread, secondLockQueryReached, secondLockQueryReturned);
        MariaDbGameRepository repository = repository(observedDataSource);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        AtomicInteger firstActionCount = new AtomicInteger();
        AtomicInteger secondActionCount = new AtomicInteger();
        Future<Object> first = null;
        Future<Object> second = null;
        try {
            first = workers.submit(() -> repository.executeCommand(fixture.game().id, fixture.commandId(),
                    fixture.requestHash(), 0, "SELECT", "first", () -> {
                        firstActionCount.incrementAndGet();
                        Object reply = advanceVersion(repository, fixture.game().id, "first-committed");
                        firstSavedAndHoldingLock.countDown();
                        await(releaseFirst, "release first versioned transaction");
                        return reply;
                    }));
            assertTrue(firstSavedAndHoldingLock.await(10, TimeUnit.SECONDS),
                    "first transaction must save version 1 while holding the game row lock");
            second = workers.submit(() -> {
                secondThread.set(Thread.currentThread());
                return repository.executeCommand(fixture.game().id, secondCommandId, secondHash, 0,
                        "SELECT", "second", () -> {
                            secondActionCount.incrementAndGet();
                            throw new AssertionError("stale expectedVersion must reject before running the action");
                        });
            });
            assertTrue(secondLockQueryReached.await(10, TimeUnit.SECONDS),
                    "second request must execute the real game-row lock query");
            assertFalse(secondLockQueryReturned.await(500, TimeUnit.MILLISECONDS),
                    "second lock query must not return while the first transaction holds the row");
            assertFalse(second.isDone(), "second request must remain blocked while first transaction owns the row lock");
            assertEquals(0, secondActionCount.get(), "stale command action must not run while waiting for the row lock");

            releaseFirst.countDown();
            assertTrue(secondLockQueryReturned.await(10, TimeUnit.SECONDS),
                    "second lock query must return after the first transaction releases the row");
            first.get(10, TimeUnit.SECONDS);
            Future<Object> submittedSecond = second;
            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> submittedSecond.get(10, TimeUnit.SECONDS));
            GameCommandConflictException conflict = assertInstanceOf(GameCommandConflictException.class, error.getCause());
            assertEquals(1, conflict.currentVersion(), "conflict must report the latest committed version");
            assertEquals(1, firstActionCount.get());
            assertEquals(0, secondActionCount.get());
            assertCommandCommitCounts(fixture.physicalDataSource(), fixture.game().id, 1, 1, 1);
        } finally {
            releaseFirst.countDown();
            awaitFuture(first);
            awaitFuture(second);
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS), "worker threads must terminate");
        }
    }

    private static Object advanceVersion(MariaDbGameRepository repository, String gameId, String reply) {
        GameState changed = repository.findById(gameId);
        changed.version++;
        changed.turnNo++;
        repository.save(changed);
        return Map.of("reply", reply, "version", changed.version);
    }

    private static ConcurrentCommandFixture concurrentCommandFixture() {
        DriverManagerDataSource physical = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        MariaDbGameRepository repository = repository(physical);
        GameState game = gameBeforeMove();
        game.id = UUID.randomUUID().toString();
        repository.save(game);
        byte[] commandId = UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] hash = new byte[32];
        java.util.Arrays.fill(hash, (byte) 4);
        return new ConcurrentCommandFixture(physical, game, commandId, hash);
    }

    private static MariaDbGameRepository repository(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        return new MariaDbGameRepository(jdbc, JSON, new DataSourceTransactionManager(dataSource));
    }

    private static DataSource observeSecondMatchLockQuery(DataSource delegate,
            AtomicReference<Thread> secondThread, CountDownLatch reached, CountDownLatch returned) {
        return proxy(DataSource.class, delegate, (dataSource, method, args) -> {
            Object result = invoke(dataSource, method, args);
            if (!method.getName().equals("getConnection") || !(result instanceof Connection connection)) return result;
            return proxy(Connection.class, connection, (rawConnection, connectionMethod, connectionArgs) -> {
                Object statement = invoke(rawConnection, connectionMethod, connectionArgs);
                if (!connectionMethod.getName().equals("prepareStatement")
                        || !(statement instanceof PreparedStatement prepared)) return statement;
                String sql = (String) connectionArgs[0];
                boolean matchLockQuery = sql.contains("FROM game_match") && sql.contains("FOR UPDATE");
                if (!matchLockQuery) return prepared;
                return proxy(PreparedStatement.class, prepared, (rawStatement, statementMethod, statementArgs) -> {
                    if (statementMethod.getName().equals("executeQuery")
                            && Thread.currentThread() == secondThread.get()) {
                        reached.countDown();
                        try {
                            return invoke(rawStatement, statementMethod, statementArgs);
                        } finally {
                            returned.countDown();
                        }
                    }
                    return invoke(rawStatement, statementMethod, statementArgs);
                });
            });
        });
    }

    private static void assertCommandCommitCounts(
            DataSource dataSource, String gameId, int version, int commands, int events) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        Long matchId = jdbc.queryForObject("SELECT id FROM game_match WHERE public_id = ?",
                Long.class, gameId);
        assertNotNull(matchId);
        assertEquals(version, jdbc.queryForObject("SELECT state_version FROM game_match WHERE id = ?", Integer.class, matchId));
        assertEquals(events, jdbc.queryForObject("SELECT last_event_seq FROM game_match WHERE id = ?", Integer.class, matchId));
        assertEquals(commands, jdbc.queryForObject("SELECT COUNT(*) FROM match_command WHERE match_id = ?", Integer.class, matchId));
        assertEquals(events, jdbc.queryForObject("SELECT COUNT(*) FROM match_event WHERE match_id = ?", Integer.class, matchId));
    }

    private static void await(CountDownLatch latch, String description) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting to " + description);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting to " + description, error);
        }
    }

    private static void awaitFuture(Future<?> future) {
        if (future == null) return;
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Preserve the test's primary assertion; the bounded wait still joins the worker.
        }
    }

    private static Long insertUser(JdbcTemplate jdbc, String nickname) {
        jdbc.update("INSERT INTO app_user (nickname) VALUES (?)", nickname);
        return jdbc.queryForObject("SELECT id FROM app_user WHERE nickname = ?", Long.class, nickname);
    }

    private static DataSource injectFailureOnThirdEventInsert(
            DataSource delegate, AtomicInteger attempts, List<String> eventTypes) {
        return proxy(DataSource.class, delegate, (dataSource, method, args) -> {
            Object result = invoke(dataSource, method, args);
            if (!method.getName().equals("getConnection") || !(result instanceof Connection connection)) return result;
            return proxy(Connection.class, connection, (rawConnection, connectionMethod, connectionArgs) -> {
                Object statement = invoke(rawConnection, connectionMethod, connectionArgs);
                if (!connectionMethod.getName().equals("prepareStatement") || !(statement instanceof PreparedStatement prepared)) {
                    return statement;
                }
                String sql = (String) connectionArgs[0];
                if (!sql.stripLeading().regionMatches(true, 0, "INSERT INTO match_event", 0,
                        "INSERT INTO match_event".length())) return prepared;
                return proxy(PreparedStatement.class, prepared, (rawStatement, statementMethod, statementArgs) -> {
                    if ((statementMethod.getName().equals("setString") || statementMethod.getName().equals("setObject"))
                            && statementArgs != null && statementArgs.length >= 2
                            && statementArgs[0] instanceof Integer parameter && parameter == 7
                            && statementArgs[1] instanceof String eventType) {
                        eventTypes.add(eventType);
                    }
                    if (statementMethod.getName().equals("executeUpdate")
                            && attempts.incrementAndGet() == 3) {
                        throw new SQLException("Injected failure for STACK event insert", "45000", 9001);
                    }
                    return invoke(rawStatement, statementMethod, statementArgs);
                });
            });
        });
    }

    private static <T> T proxy(Class<T> api, T delegate, Invocation invocation) {
        Object wrapped = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[] {api},
                (proxy, method, args) -> invocation.call(delegate, method, args));
        return api.cast(wrapped);
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    @FunctionalInterface
    private interface Invocation {
        Object call(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable;
    }

    private static DatabaseSnapshot snapshot(JdbcTemplate jdbc, String gameId) {
        long matchId = jdbc.queryForObject("SELECT id FROM game_match WHERE JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.id')) = ?",
                Long.class, gameId);
        long roomId = jdbc.queryForObject("SELECT room_id FROM game_match WHERE id = ?", Long.class, matchId);
        List<Map<String, Object>> room = jdbc.queryForList(
                "SELECT id, host_user_id, HEX(join_code) AS join_code, mode, visibility, status, watch_enabled, "
                        + "CAST(settings_json AS CHAR) AS settings_json, version_no, created_at FROM room WHERE id = ?", roomId);
        List<Map<String, Object>> match = jdbc.queryForList(
                "SELECT id, room_id, round_no, status, CAST(rules_json AS CHAR) AS rules_json, "
                        + "CAST(state_json AS CHAR) AS state_json, state_version, last_event_seq, started_at, ended_at, "
                        + "empty_since, record_public "
                        + "FROM game_match WHERE id = ?", matchId);
        List<Map<String, Object>> teams = jdbc.queryForList(
                "SELECT team_no, finish_rank, capture_count, captured_pieces, stack_count "
                        + "FROM match_team WHERE match_id = ? ORDER BY team_no", matchId);
        List<Map<String, Object>> pieces = jdbc.queryForList(
                "SELECT team_no, piece_no, location, node_no, CAST(route_json AS CHAR) AS route_json "
                        + "FROM match_piece WHERE match_id = ? ORDER BY team_no, piece_no", matchId);
        List<Map<String, Object>> commands = jdbc.queryForList(
                "SELECT HEX(command_id) AS command_id, HEX(request_hash) AS request_hash, version_after, "
                        + "CAST(reply_json AS CHAR) AS reply_json FROM match_command WHERE match_id = ? ORDER BY command_id", matchId);
        List<Map<String, Object>> events = jdbc.queryForList(
                "SELECT seq_no, HEX(command_id) AS command_id, turn_no, turn_owner, acted_by, event_type, "
                        + "CAST(body_json AS CHAR) AS body_json, occurred_at "
                        + "FROM match_event WHERE match_id = ? ORDER BY seq_no", matchId);
        return new DatabaseSnapshot(room, match, teams, pieces, commands, events);
    }

    private static GameState gameBeforeMove() {
        GameState game = new GameState();
        game.id = "b88a36a8-b1a9-4cd9-8fb6-c3db5f3a1968";
        game.createdAt = Instant.parse("2026-11-27T01:00:00Z");
        game.piecesPerTeam = 2;
        game.noPiecesPolicy = BoardEngine.NoPiecesPolicy.SPEND_ONLY;
        game.startBackDoPolicy = BoardEngine.StartBackDoPolicy.LAST_BEFORE_START;
        game.activeTeam = 0;
        game.activeParticipant = "Min";
        game.teams = new ArrayList<>(List.of(
                team("T1", 0, "Blue", "Min"), team("T2", 1, "Red", "Hong")));
        game.teams.get(0).pieces.get(0).position = 0;
        game.teams.get(0).pieces.get(1).position = 0;
        game.teams.get(1).pieces.get(0).position = 2;
        return game;
    }

    private static Team team(String id, int inputIndex, String name, String participant) {
        Team team = new Team();
        team.id = id;
        team.inputIndex = inputIndex;
        team.name = name;
        team.participants = List.of(participant);
        team.pieces.add(new Piece(id + "-P1"));
        team.pieces.add(new Piece(id + "-P2"));
        return team;
    }

    private record DatabaseSnapshot(List<Map<String, Object>> room, List<Map<String, Object>> match,
            List<Map<String, Object>> teams, List<Map<String, Object>> pieces,
            List<Map<String, Object>> commands, List<Map<String, Object>> events) {}

    private record ConcurrentCommandFixture(DriverManagerDataSource physicalDataSource, GameState game,
            byte[] commandId, byte[] requestHash) {}
}
