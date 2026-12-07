package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.Team;
import com.onbrid.yutmaru.game.BoardEngine;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentGameSnapshotIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_tournament_snapshot_test")
            .withUsername("yutmaru_test").withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private static JdbcTemplate jdbc;
    private static MariaDbGameRepository repository;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        repository = new MariaDbGameRepository(jdbc, JSON, new DataSourceTransactionManager(dataSource));
    }

    @Test
    void readsLockedAuthoritativeFinishedStatePersistedVersionAndServerEndedAt() {
        Fixture fixture = createFixture();
        var unfinished = assertThrows(GameRepository.TournamentGameSnapshotException.class,
                () -> repository.findFinishedTournamentGameSnapshot(fixture.challengeId(), fixture.gameId()));
        assertEquals(GameRepository.TournamentGameSnapshotFailure.STATUS_MISMATCH, unfinished.failure());

        GameState finished = repository.findById(fixture.gameId());
        finished.status = "FINISHED";
        finished.version = 1;
        finished.teams.get(0).rank = 1;
        finished.teams.get(1).rank = 2;
        repository.save(finished);

        GameRepository.TournamentGameSnapshot snapshot =
                repository.findFinishedTournamentGameSnapshot(fixture.challengeId(), fixture.gameId());
        assertEquals(fixture.challengeId(), snapshot.identity().challengeId());
        assertEquals(fixture.gameId(), snapshot.identity().publicGameId());
        assertEquals(fixture.persistedGameId(), snapshot.identity().persistedGameId());
        assertEquals(1, snapshot.persistedVersion());
        assertEquals(1, snapshot.game().version);
        assertEquals("FINISHED", snapshot.game().status);
        assertNotNull(snapshot.endedAt());
        assertEquals(jdbc.queryForObject("SELECT ended_at FROM game_match WHERE id=?", java.time.LocalDateTime.class,
                fixture.persistedGameId()).toInstant(java.time.ZoneOffset.UTC), snapshot.endedAt());

        snapshot.game().teams.get(0).rank = 99;
        snapshot.game().teams.get(0).participants.set(0, "Mutated");
        snapshot.game().teams.get(0).pieces.get(0).position = 12;
        snapshot.game().teams.get(0).pieces.get(0).trail.add(7);
        GameState reread = repository.findById(fixture.gameId());
        assertEquals(1, reread.teams.get(0).rank);
        assertEquals("Player1", reread.teams.get(0).participants.get(0));
        assertEquals(-1, reread.teams.get(0).pieces.get(0).position);
        assertEquals(List.of(), reread.teams.get(0).pieces.get(0).trail);
    }

    @Test
    void distinguishesIdentityMismatchMissingEndTimeAndPersistedVersionMismatch() {
        Fixture fixture = createFixture();
        var mismatch = assertThrows(GameRepository.TournamentGameSnapshotException.class,
                () -> repository.findFinishedTournamentGameSnapshot(UUID.randomUUID(), fixture.gameId()));
        assertEquals(GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH, mismatch.failure());

        GameState finished = repository.findById(fixture.gameId());
        finished.status = "FINISHED";
        finished.version = 1;
        repository.save(finished);

        jdbc.update("UPDATE game_match SET status='ACTIVE', ended_at=NULL WHERE id=?", fixture.persistedGameId());
        var statusMismatch = assertThrows(GameRepository.TournamentGameSnapshotException.class,
                () -> repository.findFinishedTournamentGameSnapshot(fixture.challengeId(), fixture.gameId()));
        assertEquals(GameRepository.TournamentGameSnapshotFailure.STATUS_MISMATCH, statusMismatch.failure());

        jdbc.update("UPDATE game_match SET status='FINISHED', ended_at=CURRENT_TIMESTAMP(6), state_version=2 WHERE id=?",
                fixture.persistedGameId());
        var versionMismatch = assertThrows(GameRepository.TournamentGameSnapshotException.class,
                () -> repository.findFinishedTournamentGameSnapshot(fixture.challengeId(), fixture.gameId()));
        assertEquals(GameRepository.TournamentGameSnapshotFailure.VERSION_MISMATCH, versionMismatch.failure());
    }

    @Test
    void v7LedgerEnforcesChallengePublicPairGameAndParticipantForeignKeys() {
        Fixture fixture = createFixture();
        Fixture other = createFixture();
        GameState finished = repository.findById(fixture.gameId());
        finished.status = "FINISHED";
        finished.version = 1;
        repository.save(finished);
        insertLedger(fixture, fixture.gameId(), fixture.persistedGameId());

        assertThrows(DataIntegrityViolationException.class,
                () -> insertLedger(fixture, fixture.gameId(), fixture.persistedGameId()));
        assertThrows(DataIntegrityViolationException.class,
                () -> insertLedger(other, fixture.gameId(), other.persistedGameId()));
        assertThrows(DataIntegrityViolationException.class,
                () -> insertLedger(other, other.gameId(), fixture.persistedGameId()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_match_game WHERE challenge_id=? "
                + "AND public_game_id=? AND game_id=?", Integer.class,
                fixture.challengeId().toString(), fixture.gameId(), fixture.persistedGameId()));
    }

    private void insertLedger(Fixture fixture, String publicGameId, long gameId) {
        jdbc.update("INSERT INTO tournament_match_game (challenge_id,public_game_id,game_id,tournament_id,round_no,"
                        + "winner_registration_id,loser_registration_id,game_version,game_ended_at) "
                        + "VALUES (?,?,?, ?,1,?,?,1,CURRENT_TIMESTAMP(6))",
                fixture.challengeId().toString(), publicGameId, gameId, fixture.tournamentId().toString(),
                fixture.winnerId().toString(), fixture.loserId().toString());
    }

    private Fixture createFixture() {
        UUID tournamentId = UUID.randomUUID();
        UUID winnerId = UUID.randomUUID();
        UUID loserId = UUID.randomUUID();
        UUID challengeId = UUID.randomUUID();
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,organizer_token_hash,game_rules_json) "
                        + "VALUES (?, 'snapshot fixture', 2, 'IMMEDIATE', 'RECRUITING', ?, '{}')",
                tournamentId.toString(), "c".repeat(64));
        insertRegistration(tournamentId, winnerId, 1);
        insertRegistration(tournamentId, loserId, 2);
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?,1,'RANDOM_LEAGUE','ACTIVE',2)", tournamentId.toString());
        jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,status) "
                        + "VALUES (?,1,?,'WAITING'),(?,1,?,'WAITING')",
                tournamentId.toString(), winnerId.toString(), tournamentId.toString(), loserId.toString());
        jdbc.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id,"
                        + "opponent_registration_id,status,created_at,expires_at,responded_at) "
                        + "VALUES (?, ?,1,?,?,'ACCEPTED',CURRENT_TIMESTAMP(6),"
                        + "DATE_ADD(CURRENT_TIMESTAMP(6), INTERVAL 10 MINUTE),CURRENT_TIMESTAMP(6))",
                challengeId.toString(), tournamentId.toString(), winnerId.toString(), loserId.toString());

        GameState game = new GameState();
        game.id = UUID.randomUUID().toString();
        game.createdAt = Instant.now();
        game.piecesPerTeam = 2;
        game.noPiecesPolicy = BoardEngine.NoPiecesPolicy.SPEND_ONLY;
        game.startBackDoPolicy = BoardEngine.StartBackDoPolicy.LAST_BEFORE_START;
        game.teams = List.of(team("T1", 0, "Blue"), team("T2", 1, "Red"));
        game.teams.get(0).participants = new java.util.ArrayList<>(List.of("Player1"));
        game.teams.get(1).participants = new java.util.ArrayList<>(List.of("Player2"));
        game.teams.get(0).pieces.add(new Piece("T1-1"));
        game.teams.get(1).pieces.add(new Piece("T2-1"));
        GameRepository.TournamentGame created = repository.createOrGetTournamentGame(challengeId, game);
        Fixture fixture = new Fixture(tournamentId, winnerId, loserId, challengeId,
                created.identity().publicGameId(), created.identity().persistedGameId());
        jdbc.update("UPDATE game_match SET started_at=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 MINUTE) WHERE id=?",
                fixture.persistedGameId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM game_match WHERE id=? AND status='ACTIVE' "
                        + "AND ended_at IS NULL AND started_at < CURRENT_TIMESTAMP(6) "
                        + "AND started_at >= DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 2 MINUTE)",
                Integer.class, fixture.persistedGameId()),
                "game creation must persist an active match; use DB clock for the later finish-time constraint");
        return fixture;
    }

    private void insertRegistration(UUID tournamentId, UUID registrationId, int number) {
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,?,?,?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                registrationId.toString(), tournamentId.toString(), number, "Player" + number,
                String.format("%064x", number));
    }

    private static Team team(String id, int index, String name) {
        Team team = new Team();
        team.id = id;
        team.inputIndex = index;
        team.name = name;
        team.participants = List.of();
        return team;
    }

    private record Fixture(UUID tournamentId, UUID winnerId, UUID loserId, UUID challengeId,
            String gameId, long persistedGameId) {}
}
