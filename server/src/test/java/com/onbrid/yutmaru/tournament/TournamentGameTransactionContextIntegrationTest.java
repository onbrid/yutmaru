package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onbrid.yutmaru.YutmaruApplication;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.Team;
import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.MariaDbGameRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(classes = YutmaruApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("db")
@Testcontainers(disabledWithoutDocker = true)
class TournamentGameTransactionContextIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final String TOURNAMENT_ID = "b7ec7451-3f0b-4af1-9303-dce9048a0401";
    private static final String GAME_ID = "9baf489a-a173-449b-8c4f-44385377ff62";
    private static final String CHALLENGE_ID = "f12048ae-ff95-4f12-8b92-6ecfdcbe7a39";
    private static final String BLUE_REGISTRATION_ID = "47dcb5fc-1999-4f4f-8c58-58785b7d71cd";
    private static final String RED_REGISTRATION_ID = "899898a4-88e6-4323-afc2-959244e74064";
    private static final String BRACKET_TOURNAMENT_ID = "6106e2e4-6cdd-4583-ae2b-1fbb646f9d1d";
    private static final String BRACKET_GAME_ID = "b933e537-89db-47a5-b5d2-32e5ef6f4e5b";
    private static final String BRACKET_MATCH_ID = "1532c0ce-9ec2-43d6-8d92-e9d6dd56ca1f";
    private static final String BRACKET_BLUE_ID = "ce53b78c-af25-4e5a-aa3a-00b74f456a5f";
    private static final String BRACKET_RED_ID = "649f9689-4ee0-4226-83a9-66ebf3165c4a";
    private static final String MANAGER_TOKEN = "bracket-transaction-manager";

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_tx_context_test")
            .withUsername("yutmaru_test")
            .withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("YUTMARU_DB_URL", DATABASE::getJdbcUrl);
        properties.add("YUTMARU_DB_USERNAME", DATABASE::getUsername);
        properties.add("YUTMARU_DB_PASSWORD", DATABASE::getPassword);
    }

    @Autowired private TournamentService tournamentService;
    @Autowired private TournamentRepository tournamentRepository;
    @Autowired private GameRepository gameRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactionManager;
    @BeforeAll
    static void migrateSchema() {
        Flyway.configure()
                .dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void springRepositoriesShareRequiredTransactionAndRollBackTogether() {
        MariaDbTournamentRepository mariadbTournament = assertInstanceOf(
                MariaDbTournamentRepository.class, tournamentRepository);
        MariaDbGameRepository mariadbGame = assertInstanceOf(MariaDbGameRepository.class, gameRepository);
        assertSame(tournamentRepository, ReflectionTestUtils.getField(tournamentService, "repository"));
        assertSame(gameRepository, ReflectionTestUtils.getField(tournamentService, "games"));

        JdbcTemplate tournamentJdbc = (JdbcTemplate) ReflectionTestUtils.getField(mariadbTournament, "jdbc");
        JdbcTemplate gameJdbc = (JdbcTemplate) ReflectionTestUtils.getField(mariadbGame, "jdbc");
        assertSame(jdbc, tournamentJdbc);
        assertSame(jdbc, gameJdbc);
        assertSame(dataSource, jdbc.getDataSource());
        assertSame(dataSource, ((DataSourceTransactionManager) transactionManager).getDataSource());

        TransactionTemplate tournamentTransactions = (TransactionTemplate)
                ReflectionTestUtils.getField(mariadbTournament, "transactions");
        TransactionTemplate gameTransactions = (TransactionTemplate)
                ReflectionTestUtils.getField(mariadbGame, "transactions");
        assertSame(transactionManager, tournamentTransactions.getTransactionManager());
        assertSame(transactionManager, gameTransactions.getTransactionManager());

        seedTournament();
        int gameCountBeforeFailure = jdbc.queryForObject("SELECT COUNT(*) FROM game_match", Integer.class);
        int identityCountBeforeFailure = jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_game_identity", Integer.class);
        RuntimeException deliberateFailure = new RuntimeException("rollback transaction context proof");
        RuntimeException thrown = assertThrows(RuntimeException.class, () -> new TransactionTemplate(transactionManager)
                .execute(status -> {
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                    assertNotNull(TransactionSynchronizationManager.getResource(dataSource));

                    GameRepository.TournamentGame game = tournamentRepository.transact(TOURNAMENT_ID, tx -> {
                        TournamentChallenge challenge = tx.challenge(CHALLENGE_ID).orElseThrow();
                        assertEquals(TournamentChallenge.Status.ACCEPTED, challenge.status());
                        GameRepository.TournamentGame created = gameRepository.createOrGetTournamentGame(
                                UUID.fromString(CHALLENGE_ID), gameState());
                        tx.saveChallenge(challenge.activate(created.identity().persistedGameId()));
                        return created;
                    });

                    assertEquals("ACTIVE", jdbc.queryForObject(
                            "SELECT status FROM tournament_challenge WHERE id=?", String.class, CHALLENGE_ID));
                    assertEquals(1, jdbc.queryForObject(
                            "SELECT COUNT(*) FROM game_match WHERE public_id=?", Integer.class, GAME_ID));
                    assertEquals(1, jdbc.queryForObject(
                            "SELECT COUNT(*) FROM tournament_game_identity WHERE challenge_id=?", Integer.class,
                            CHALLENGE_ID));
                    throw deliberateFailure;
                }));

        assertSame(deliberateFailure, thrown);
        assertEquals("ACCEPTED", jdbc.queryForObject(
                "SELECT status FROM tournament_challenge WHERE id=?", String.class, CHALLENGE_ID));
        assertNull(jdbc.queryForObject(
                "SELECT game_id FROM tournament_challenge WHERE id=?", Long.class, CHALLENGE_ID));
        assertEquals(gameCountBeforeFailure,
                jdbc.queryForObject("SELECT COUNT(*) FROM game_match", Integer.class));
        assertEquals(identityCountBeforeFailure, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_game_identity", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM room WHERE id NOT IN (SELECT room_id FROM game_match)", Integer.class));

        GameRepository.TournamentGame committed = new TransactionTemplate(transactionManager).execute(status -> {
            GameRepository.TournamentGame game = tournamentRepository.transact(TOURNAMENT_ID, tx -> {
                TournamentChallenge challenge = tx.challenge(CHALLENGE_ID).orElseThrow();
                assertEquals(TournamentChallenge.Status.ACCEPTED, challenge.status());
                GameRepository.TournamentGame created = gameRepository.createOrGetTournamentGame(
                        UUID.fromString(CHALLENGE_ID), gameState());
                tx.saveChallenge(challenge.activate(created.identity().persistedGameId()));
                return created;
            });
            GameRepository.TournamentGame retry = gameRepository.createOrGetTournamentGame(
                    UUID.fromString(CHALLENGE_ID), gameState());
            assertEquals(game.identity(), retry.identity());
            return game;
        });

        assertNotNull(committed);
        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT status FROM tournament_challenge WHERE id=?", String.class, CHALLENGE_ID));
        assertEquals(committed.identity().persistedGameId(), jdbc.queryForObject(
                "SELECT game_id FROM tournament_challenge WHERE id=?", Long.class, CHALLENGE_ID));
        assertEquals(committed.identity().publicGameId(), jdbc.queryForObject(
                "SELECT public_game_id FROM tournament_game_identity WHERE challenge_id=?", String.class,
                CHALLENGE_ID));
        assertEquals(committed.identity().persistedGameId(), jdbc.queryForObject(
                "SELECT game_id FROM tournament_game_identity WHERE challenge_id=?", Long.class, CHALLENGE_ID));
        assertEquals(gameCountBeforeFailure + 1,
                jdbc.queryForObject("SELECT COUNT(*) FROM game_match", Integer.class));
        assertEquals(identityCountBeforeFailure + 1,
                jdbc.queryForObject("SELECT COUNT(*) FROM tournament_game_identity", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM room WHERE id NOT IN (SELECT room_id FROM game_match)", Integer.class));
    }

    @Test
    void bracketGameServiceCreatesAndReplaysAtomicallyAcrossSpringRepositories() {
        MariaDbTournamentRepository mariaDbTournament = assertInstanceOf(
                MariaDbTournamentRepository.class, tournamentRepository);
        MariaDbGameRepository mariaDbGame = assertInstanceOf(MariaDbGameRepository.class, gameRepository);
        assertSame(tournamentRepository, ReflectionTestUtils.getField(tournamentService, "repository"));
        assertSame(gameRepository, ReflectionTestUtils.getField(tournamentService, "games"));
        assertSame(jdbc, ReflectionTestUtils.getField(mariaDbTournament, "jdbc"));
        assertSame(jdbc, ReflectionTestUtils.getField(mariaDbGame, "jdbc"));
        assertSame(transactionManager, ((TransactionTemplate)
                ReflectionTestUtils.getField(mariaDbTournament, "transactions")).getTransactionManager());
        assertSame(transactionManager, ((TransactionTemplate)
                ReflectionTestUtils.getField(mariaDbGame, "transactions")).getTransactionManager());

        seedBracketMatch();
        int bracketGameCountBeforeFailure = jdbc.queryForObject("SELECT COUNT(*) FROM game_match", Integer.class);
        int roomCountBeforeFailure = jdbc.queryForObject("SELECT COUNT(*) FROM room", Integer.class);

        jdbc.execute("CREATE TRIGGER fail_bracket_game_event BEFORE INSERT ON tournament_event "
                + "FOR EACH ROW BEGIN IF NEW.action='BRACKET_GAME_CREATED' THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='intentional bracket event failure'; "
                + "END IF; END");
        try {
            assertThrows(RuntimeException.class, () -> tournamentService.createOrRecoverBracketGame(
                    BRACKET_TOURNAMENT_ID, 2, BRACKET_MATCH_ID, MANAGER_TOKEN));
        } finally {
            jdbc.execute("DROP TRIGGER fail_bracket_game_event");
        }
        TournamentBracketMatch afterRollback = tournamentRepository.transact(BRACKET_TOURNAMENT_ID, tx ->
                tx.bracketMatch(2, BRACKET_MATCH_ID).orElseThrow());
        assertEquals(TournamentBracketMatch.Status.SCHEDULED, afterRollback.status());
        assertNull(afterRollback.publicGameId());
        assertNull(afterRollback.gameId());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id=?",
                Integer.class, BRACKET_MATCH_ID));
        assertEquals(bracketGameCountBeforeFailure,
                jdbc.queryForObject("SELECT COUNT(*) FROM game_match", Integer.class));
        assertEquals(roomCountBeforeFailure,
                jdbc.queryForObject("SELECT COUNT(*) FROM room", Integer.class));

        TournamentViews.BracketGameStarted created = tournamentService.createOrRecoverBracketGame(
                BRACKET_TOURNAMENT_ID, 2, BRACKET_MATCH_ID, MANAGER_TOKEN);
        assertEquals(TournamentBracketMatch.Status.ACTIVE, created.status());
        assertEquals(BRACKET_MATCH_ID, created.matchId());

        TournamentBracketMatch persistedMatch = tournamentRepository.transact(BRACKET_TOURNAMENT_ID, tx ->
                tx.bracketMatch(2, BRACKET_MATCH_ID).orElseThrow());
        GameRepository.TournamentBracketGameIdentity identity = gameRepository
                .findTournamentBracketGameIdentityByMatchId(UUID.fromString(BRACKET_MATCH_ID));
        assertEquals(created.publicGameId(), persistedMatch.publicGameId());
        assertNotNull(persistedMatch.gameId());
        assertEquals(created.publicGameId(), identity.publicGameId());
        assertEquals(persistedMatch.gameId().longValue(), identity.persistedGameId());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id=?",
                Integer.class, BRACKET_MATCH_ID));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id=?",
                Integer.class, created.publicGameId()));

        TournamentViews.BracketGameStarted replay = tournamentService.createOrRecoverBracketGame(
                BRACKET_TOURNAMENT_ID, 2, BRACKET_MATCH_ID, MANAGER_TOKEN);
        assertTrue(replay.replayed());
        assertEquals(created.publicGameId(), replay.publicGameId());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_bracket_game_identity WHERE bracket_match_id=?",
                Integer.class, BRACKET_MATCH_ID));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE public_id=?",
                Integer.class, created.publicGameId()));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? AND action='BRACKET_GAME_CREATED' "
                        + "AND entity_id=?", Integer.class, BRACKET_TOURNAMENT_ID, BRACKET_MATCH_ID));
    }

    private void seedBracketMatch() {
        jdbc.update("DELETE FROM tournament WHERE id=?", BRACKET_TOURNAMENT_ID);
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        TournamentRules rules = new TournamentRules(2, false, BoardEngine.NoPiecesPolicy.SPEND_ONLY,
                BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, true);
        tournamentRepository.transact(BRACKET_TOURNAMENT_ID, tx -> {
            tx.saveTournament(new Tournament(BRACKET_TOURNAMENT_ID, "Bracket transaction", 8,
                    ApprovalMode.ORGANIZER, TournamentStatus.REGISTRATION_CLOSED, false,
                    sha256(MANAGER_TOKEN), now, 0, rules));
            tx.saveRegistration(new TournamentRegistration(BRACKET_BLUE_ID, BRACKET_TOURNAMENT_ID, 1,
                    "Blue bracket player", "3".repeat(64), RegistrationStatus.CONFIRMED, now, null, null));
            tx.saveRegistration(new TournamentRegistration(BRACKET_RED_ID, BRACKET_TOURNAMENT_ID, 2,
                    "Red bracket player", "4".repeat(64), RegistrationStatus.CONFIRMED, now, null, null));
            tx.saveRound(new TournamentRound(BRACKET_TOURNAMENT_ID, 2, TournamentRound.Type.FINAL,
                    TournamentRound.Status.ACTIVE, 1, null, now, null, 0));
            tx.saveRoundParticipant(new TournamentRoundParticipant(BRACKET_TOURNAMENT_ID, 2, BRACKET_BLUE_ID,
                    0, TournamentRoundParticipant.Status.ACTIVE, now, 0));
            tx.saveRoundParticipant(new TournamentRoundParticipant(BRACKET_TOURNAMENT_ID, 2, BRACKET_RED_ID,
                    0, TournamentRoundParticipant.Status.ACTIVE, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch(BRACKET_MATCH_ID, BRACKET_TOURNAMENT_ID, 2, 1,
                    BRACKET_BLUE_ID, BRACKET_RED_ID, TournamentBracketMatch.Status.SCHEDULED,
                    null, null, null, null, null, null, null, now, 0));
            return null;
        });
    }

    private String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void seedTournament() {
        jdbc.update("DELETE FROM tournament WHERE id=?", TOURNAMENT_ID);
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,"
                        + "organizer_token_hash,game_rules_json) VALUES (?,?,?,?,'RECRUITING',0,?,?)",
                TOURNAMENT_ID, "Transaction context", 8, "ORGANIZER", "0".repeat(64),
                "{\"piecesPerTeam\":4,\"backDoEnabled\":false,\"noPiecesPolicy\":\"PLACE_FIRST\","
                        + "\"startBackDoPolicy\":\"LAST_BEFORE_START\",\"determineTeamOrder\":true}");
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        tournamentRepository.transact(TOURNAMENT_ID, tx -> {
            tx.saveRegistration(new TournamentRegistration(BLUE_REGISTRATION_ID, TOURNAMENT_ID, 1, "Blue player",
                    "1".repeat(64), RegistrationStatus.CONFIRMED, now, null, null));
            tx.saveRegistration(new TournamentRegistration(RED_REGISTRATION_ID, TOURNAMENT_ID, 2, "Red player",
                    "2".repeat(64), RegistrationStatus.CONFIRMED, now, null, null));
            tx.saveRound(new TournamentRound(TOURNAMENT_ID, 1, TournamentRound.Type.RANDOM_LEAGUE,
                    TournamentRound.Status.ACTIVE, 2, now.plusSeconds(3600), now, null, 0));
            tx.saveRoundParticipant(new TournamentRoundParticipant(TOURNAMENT_ID, 1, BLUE_REGISTRATION_ID,
                    0, TournamentRoundParticipant.Status.ACTIVE, now, 0));
            tx.saveRoundParticipant(new TournamentRoundParticipant(TOURNAMENT_ID, 1, RED_REGISTRATION_ID,
                    0, TournamentRoundParticipant.Status.ACTIVE, now, 0));
            tx.saveChallenge(new TournamentChallenge(CHALLENGE_ID, TOURNAMENT_ID, BLUE_REGISTRATION_ID,
                    RED_REGISTRATION_ID, now, now.plusSeconds(3600), now, null, TournamentChallenge.Status.ACCEPTED));
            return null;
        });
    }

    private GameState gameState() {
        GameState game = new GameState();
        game.id = GAME_ID;
        game.createdAt = Instant.parse("2026-12-04T00:00:00Z");
        game.piecesPerTeam = 2;
        game.noPiecesPolicy = BoardEngine.NoPiecesPolicy.SPEND_ONLY;
        game.startBackDoPolicy = BoardEngine.StartBackDoPolicy.LAST_BEFORE_START;
        game.activeTeam = 0;
        game.activeParticipant = "Blue player";
        game.teams = List.of(team("T1", 0, "Blue", "Blue player"), team("T2", 1, "Red", "Red player"));
        return game;
    }

    private Team team(String id, int inputIndex, String name, String participant) {
        Team team = new Team();
        team.id = id;
        team.inputIndex = inputIndex;
        team.name = name;
        team.participants = List.of(participant);
        team.pieces.add(new Piece(id + "-P1"));
        team.pieces.add(new Piece(id + "-P2"));
        return team;
    }
}
