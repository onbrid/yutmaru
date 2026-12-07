package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.Team;
import com.onbrid.yutmaru.api.GameCommandConflictException;
import com.onbrid.yutmaru.api.GameService;
import com.onbrid.yutmaru.api.LobbyJoinConflictException;
import com.onbrid.yutmaru.game.BoardEngine;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Verifies fixed bracket seat claims and command locking across independent MariaDB repositories. */
@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentBracketAdmissionIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_bracket_admission_test")
            .withUsername("yutmaru_test").withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
    }

    @Test
    void concurrentIndependentRepositoriesAllowOnlyOneDeviceToClaimTheSameBracketSeat() throws Exception {
        JdbcTemplate setup = jdbc(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        UUID matchId = insertMatch(setup);
        String publicGameId = UUID.randomUUID().toString();
        GameRepository firstRepository = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        GameRepository secondRepository = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        firstRepository.createOrGetTournamentBracketGame(matchId, game(publicGameId));
        GameService firstService = new GameService(firstRepository, () -> false);
        GameService secondService = new GameService(secondRepository, () -> false);
        String firstDevice = UUID.randomUUID().toString();
        String secondDevice = UUID.randomUUID().toString();
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = workers.submit(() -> claim(firstService, matchId, publicGameId, firstDevice, start));
            Future<Boolean> second = workers.submit(() -> claim(secondService, matchId, publicGameId, secondDevice, start));
            boolean firstClaimed = first.get(20, TimeUnit.SECONDS);
            boolean secondClaimed = second.get(20, TimeUnit.SECONDS);
            assertTrue(firstClaimed ^ secondClaimed, "exactly one device must own the fixed slot");
            assertEquals(1, firstRepository.findById(publicGameId).deviceRoster.size());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void bracketCommandKeepsIdempotencyVersionAndMatchIdentityWithinTransaction() {
        JdbcTemplate jdbc = jdbc(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        UUID matchId = insertMatch(jdbc);
        String publicGameId = UUID.randomUUID().toString();
        GameRepository first = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        GameRepository second = repository(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        first.createOrGetTournamentBracketGame(matchId, game(publicGameId));
        byte[] commandId = "bracket-seat-command".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] requestHash = new byte[32];
        java.util.concurrent.atomic.AtomicInteger actionCount = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<Object> action = () -> {
            actionCount.incrementAndGet();
            GameState state = first.findById(publicGameId);
            state.version++;
            state.turnNo++;
            first.save(state);
            return Map.of("version", state.version, "result", "committed");
        };

        Object response = first.executeTournamentBracketCommand(matchId, publicGameId, commandId,
                requestHash, 0, "SELECT", "GEOL", action);
        GameCommandConflictException stale = assertThrows(GameCommandConflictException.class,
                () -> first.executeTournamentBracketCommand(matchId, publicGameId,
                        "another-command".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        new byte[32], 0, "SELECT", "MO", action));
        assertEquals(1, stale.currentVersion());
        String tournamentId = jdbc.queryForObject(
                "SELECT tournament_id FROM tournament_bracket_match WHERE id = ?", String.class, matchId.toString());
        jdbc.update("UPDATE tournament SET status = 'COMPLETED' WHERE id = ?", tournamentId);
        jdbc.update("UPDATE tournament_bracket_match SET status = 'CANCELLED' WHERE id = ?", matchId.toString());

        Object replay = second.executeTournamentBracketCommand(matchId, publicGameId, commandId,
                requestHash, 0, "SELECT", "GEOL", action);
        assertEquals(JSON.readTree(JSON.writeValueAsString(response)), JSON.readTree(JSON.writeValueAsString(replay)));
        assertEquals(1, actionCount.get());
        assertThrows(GameCommandConflictException.class,
                () -> second.executeTournamentBracketCommand(matchId, publicGameId, commandId,
                        new byte[] {1}, 0, "SELECT", "MO", action));
        assertThrows(java.util.NoSuchElementException.class,
                () -> first.executeTournamentBracketCommand(matchId, publicGameId,
                        "new-after-close".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        new byte[32], -1, "SELECT", "MO", action));
        assertThrows(java.util.NoSuchElementException.class,
                () -> first.executeTournamentBracketCommand(matchId, UUID.randomUUID().toString(),
                        "identity-mismatch".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        new byte[32], -1, "SELECT", "MO", action));
        assertThrows(java.util.NoSuchElementException.class,
                () -> first.executeTournamentBracketCommand(UUID.randomUUID(), publicGameId,
                        "wrong-match".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        new byte[32], -1, "SELECT", "MO", action));
        assertEquals(1, actionCount.get());
    }

    private static boolean claim(GameService service, UUID matchId, String gameId, String deviceId,
            CyclicBarrier start) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            service.joinTournamentBracketParticipant(matchId.toString(), gameId, deviceId, "T1", "Alpha");
            return true;
        } catch (LobbyJoinConflictException occupied) {
            return false;
        }
    }

    private static UUID insertMatch(JdbcTemplate jdbc) {
        String tournamentId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,organizer_token_hash,game_rules_json) "
                        + "VALUES (?, 'bracket admission test', 2, 'IMMEDIATE', 'REGISTRATION_CLOSED', ?, '{}')",
                tournamentId, "0".repeat(64));
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?, 2, 'FINAL', 'ACTIVE', 1)", tournamentId);
        UUID matchId = UUID.randomUUID();
        jdbc.update("INSERT INTO tournament_bracket_match (id,tournament_id,round_no,match_order,status,created_at) "
                        + "VALUES (?, ?, 2, 1, 'SCHEDULED', CURRENT_TIMESTAMP(6))",
                matchId.toString(), tournamentId);
        return matchId;
    }

    private static GameState game(String publicId) {
        GameState game = new GameState();
        game.id = publicId;
        game.createdAt = Instant.parse("2026-12-01T00:00:00Z");
        game.status = "PLAYING";
        game.piecesPerTeam = 2;
        game.noPiecesPolicy = BoardEngine.NoPiecesPolicy.SPEND_ONLY;
        game.startBackDoPolicy = BoardEngine.StartBackDoPolicy.LAST_BEFORE_START;
        game.activeTeam = 0;
        game.activeParticipant = "Alpha";
        game.deviceRoster = new ArrayList<>();
        game.teams = new ArrayList<>(List.of(team("T1", 0, "Blue", "Alpha"), team("T2", 1, "Red", "Beta")));
        return game;
    }

    private static Team team(String id, int inputIndex, String name, String participant) {
        Team team = new Team();
        team.id = id;
        team.inputIndex = inputIndex;
        team.name = name;
        team.participantCapacity = 1;
        team.participants = new ArrayList<>(List.of(participant));
        team.pieces.add(new Piece(id + "-P1"));
        team.pieces.add(new Piece(id + "-P2"));
        return team;
    }

    private static JdbcTemplate jdbc(DataSource dataSource) { return new JdbcTemplate(dataSource); }

    private static GameRepository repository(DataSource dataSource) {
        return new MariaDbGameRepository(jdbc(dataSource), JSON, new DataSourceTransactionManager(dataSource));
    }
}
