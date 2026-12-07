package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Exercises V1-V4 against MariaDB itself. Participant-level challenge/game
 * exclusivity is intentionally not claimed by schema uniqueness: every
 * transaction changing these rows must first lock the tournament parent row.
 */
@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentRoundOneSchemaTest {
    private static final String IMAGE = "mariadb:10.11.16";
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_round_one_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateAllVersions() {
        Flyway flyway = Flyway.configure()
                .dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration")
                .target("4")
                .load();
        var result = flyway.migrate();
        assertEquals(4, result.migrationsExecuted, "V1 through V4 should migrate on a clean MariaDB schema");

        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
    }

    @Test
    void migrationCreatesRoundParticipantAndChallengeColumnsAndConstraints() {
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables "
                + "WHERE table_schema=DATABASE() AND table_name IN "
                + "('tournament_round','tournament_round_participant','tournament_challenge')", Integer.class));

        assertColumns("tournament_round", "round_type", "status", "target_qualifiers", "deadline_at",
                "started_at", "ended_at", "version_no");
        assertColumns("tournament_round_participant", "registration_id", "wins", "status");
        assertColumns("tournament_challenge", "challenger_registration_id", "opponent_registration_id",
                "status", "created_at", "expires_at", "responded_at", "game_id");

        assertConstraint("fk_tournament_round_tournament", "FOREIGN KEY");
        assertConstraint("fk_round_participant_round", "FOREIGN KEY");
        assertConstraint("fk_round_participant_registration", "FOREIGN KEY");
        assertConstraint("fk_tournament_challenge_challenger", "FOREIGN KEY");
        assertConstraint("fk_tournament_challenge_opponent", "FOREIGN KEY");
        assertConstraint("fk_tournament_challenge_game", "FOREIGN KEY");
        assertConstraint("uq_tournament_challenge_game", "UNIQUE");
    }

    @Test
    void roundIsUniqueWithinTournamentAndRoundAndRegistrationForeignKeysAreEnforced() {
        Fixture fixture = fixture(1);
        assertThrows(DataAccessException.class, () -> insertRound(fixture.tournamentId(), 1, 1));

        String otherTournament = createTournament();
        assertThrows(DataAccessException.class, () -> insertParticipant(
                fixture.tournamentId(), 1, registration(otherTournament, 1), 0, "WAITING"));
        assertThrows(DataAccessException.class, () -> insertParticipant(
                fixture.tournamentId(), 2, fixture.firstRegistration(), 0, "WAITING"));
    }

    @Test
    void targetAndChallengeChecksAreEnforced() {
        String tournamentId = createTournament();
        String first = registration(tournamentId, 1);
        String second = registration(tournamentId, 2);
        insertRound(tournamentId, 1, 2);
        insertParticipant(tournamentId, 1, first, 0, "WAITING");
        insertParticipant(tournamentId, 1, second, 0, "WAITING");

        assertThrows(DataAccessException.class, () -> insertRound(tournamentId, 2, 0));
        assertThrows(DataAccessException.class, () -> insertChallenge(UUID.randomUUID().toString(), tournamentId,
                first, first, "PENDING", null));
    }

    @Test
    void gameIdIsNullableButUniqueWhenPresent() {
        Fixture fixture = fixture(2);
        String third = registration(fixture.tournamentId(), 3);
        String fourth = registration(fixture.tournamentId(), 4);
        insertParticipant(fixture.tournamentId(), 1, third, 0, "WAITING");
        insertParticipant(fixture.tournamentId(), 1, fourth, 0, "WAITING");

        insertChallenge(UUID.randomUUID().toString(), fixture.tournamentId(), fixture.firstRegistration(),
                fixture.secondRegistration(), "PENDING", null);
        long gameId = createGameMatch();
        insertChallenge(UUID.randomUUID().toString(), fixture.tournamentId(), third, fourth, "ACTIVE", gameId);
        assertThrows(DataAccessException.class, () -> insertChallenge(UUID.randomUUID().toString(),
                fixture.tournamentId(), fixture.firstRegistration(), fixture.secondRegistration(), "ACTIVE", gameId));
        assertThrows(DataAccessException.class, () -> insertChallenge(UUID.randomUUID().toString(),
                fixture.tournamentId(), fixture.firstRegistration(), fixture.secondRegistration(), "ACTIVE", gameId + 1));
        insertChallenge(UUID.randomUUID().toString(), fixture.tournamentId(), fixture.firstRegistration(),
                fixture.secondRegistration(), "EXPIRED", null);
        insertChallenge(UUID.randomUUID().toString(), fixture.tournamentId(), fixture.firstRegistration(),
                fixture.secondRegistration(), "CANCELLED_BY_ROUND_CLOSE", null);
        insertChallenge(UUID.randomUUID().toString(), fixture.tournamentId(), fixture.firstRegistration(),
                fixture.secondRegistration(), "ACCEPTED", null);
    }

    @Test
    void respondedAtIsRequiredOnlyForChallengesWithParticipantResponse() {
        Fixture fixture = fixture(2);
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id,"
                        + "opponent_registration_id,status,created_at,expires_at,responded_at) "
                        + "VALUES (?,?,1,?,?,'PENDING','2026-12-04 00:00:00','2026-12-04 00:10:00',"
                        + "'2026-12-04 00:01:00')",
                UUID.randomUUID().toString(), fixture.tournamentId(), fixture.firstRegistration(), fixture.secondRegistration()));
    }

    private Fixture fixture(int qualifierTarget) {
        String tournamentId = createTournament();
        String first = registration(tournamentId, 1);
        String second = registration(tournamentId, 2);
        insertRound(tournamentId, 1, qualifierTarget);
        insertParticipant(tournamentId, 1, first, 0, "WAITING");
        insertParticipant(tournamentId, 1, second, 0, "WAITING");
        return new Fixture(tournamentId, first, second);
    }

    private String createTournament() {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,"
                        + "organizer_token_hash,game_rules_json,game_rules_version) "
                        + "VALUES (?,? ,8,'IMMEDIATE','RECRUITING',0,?,'{}',1)",
                id, "Round-one schema", "a".repeat(64));
        return id;
    }

    private String registration(String tournamentId, int participantNumber) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,?,?,?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                id, tournamentId, participantNumber, "참가자" + participantNumber,
                String.format("%064x", participantNumber));
        return id;
    }

    private long createGameMatch() {
        long userId = insertGeneratedId("INSERT INTO app_user (nickname) VALUES (?)", "round-one-test");
        jdbc.update("INSERT INTO room (host_user_id,join_code,mode,settings_json) VALUES (?,?, 'ONLINE','{}')",
                userId, UUID.randomUUID().toString().replace("-", "").getBytes(StandardCharsets.US_ASCII));
        long roomId = jdbc.queryForObject("SELECT id FROM room WHERE host_user_id=? ORDER BY id DESC LIMIT 1", Long.class, userId);
        jdbc.update("INSERT INTO game_match (room_id,round_no,status,rules_json,state_json,started_at) "
                        + "VALUES (?,1,'ORDERING','{}','{}','2026-12-04 00:00:00')", roomId);
        return jdbc.queryForObject("SELECT id FROM game_match WHERE room_id=?", Long.class, roomId);
    }

    private long insertGeneratedId(String sql, String value) {
        var keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, value);
            return statement;
        }, keyHolder);
        return Objects.requireNonNull(keyHolder.getKey()).longValue();
    }

    private void insertRound(String tournamentId, int roundNo, int target) {
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?,?,'RANDOM_LEAGUE','PLANNED',?)", tournamentId, roundNo, target);
    }

    private void insertParticipant(String tournamentId, int roundNo, String registrationId, int wins, String status) {
        jdbc.update("INSERT INTO tournament_round_participant "
                        + "(tournament_id,round_no,registration_id,wins,status) VALUES (?,?,?,?,?)",
                tournamentId, roundNo, registrationId, wins, status);
    }

    private void insertChallenge(String id, String tournamentId, String challenger, String opponent,
                                 String status, Long gameId) {
        jdbc.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id,"
                        + "opponent_registration_id,status,created_at,expires_at,responded_at,game_id) "
                        + "VALUES (?,?,1,?,?,?,?,?,?,?)",
                id, tournamentId, challenger, opponent, status, "2026-12-04 00:00:00.000000",
                "2026-12-04 00:10:00.000000",
                java.util.Set.of("PENDING", "EXPIRED", "CANCELLED", "CANCELLED_BY_ROUND_CLOSE").contains(status)
                        ? null : "2026-12-04 00:01:00.000000", gameId);
    }

    private void assertColumns(String table, String... columns) {
        for (String column : columns) {
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name=? AND column_name=?", Integer.class, table, column),
                    table + "." + column + " should exist");
        }
    }

    private void assertConstraint(String name, String type) {
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.table_constraints "
                + "WHERE constraint_schema=DATABASE() AND constraint_name=? AND constraint_type=?", Integer.class, name, type),
                name + " should be a " + type + " constraint");
    }

    private record Fixture(String tournamentId, String firstRegistration, String secondRegistration) { }
}
