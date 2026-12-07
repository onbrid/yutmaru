package com.onbrid.yutmaru.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Ensures V5 preserves V4 tournament challenge links before V6 adds UUID constraints. */
@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentGameIdentityMigrationIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final String GAME_UUID = "a0a0a0a0-1111-4222-8333-444444444444";
    private static final String GAME_UUID_SECOND = "a1a1a1a1-1111-4222-8333-444444444444";
    private static final String TOURNAMENT_ID = "b0b0b0b0-1111-4222-8333-444444444444";
    private static final String REGISTRATION_A = "c0c0c0c0-1111-4222-8333-444444444444";
    private static final String REGISTRATION_B = "d0d0d0d0-1111-4222-8333-444444444444";
    private static final String ACTIVE_CHALLENGE = "e0e0e0e0-1111-4222-8333-444444444444";
    private static final String ACTIVE_CHALLENGE_SECOND = "e0e0e0e0-1111-4222-8333-444444444445";
    private static final String NULL_GAME_CHALLENGE = "f0f0f0f0-1111-4222-8333-444444444444";

    @Container
    private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_identity_migration_test")
            .withUsername("yutmaru_test")
            .withPassword("yutmaru_test")
            .withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateToV4AndSeedLegacyRows() {
        Flyway.configure()
                .dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration")
                .target("4")
                .load()
                .migrate();

        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        seedTournamentGameAndChallenges();
    }

    @Test
    void failedV5CanBeRepairedAndRerunWithoutCreatingAnotherSchema() {
        Flyway flyway = flyway(DATABASE.getJdbcUrl());
        Long gameId = jdbc.queryForObject("SELECT game_id FROM tournament_challenge WHERE id=?",
                Long.class, ACTIVE_CHALLENGE);
        Long secondGameId = jdbc.queryForObject("SELECT game_id FROM tournament_challenge WHERE id=?",
                Long.class, ACTIVE_CHALLENGE_SECOND);
        assertNotNull(gameId);
        assertNotNull(secondGameId);
        jdbc.update("UPDATE game_match SET state_json=JSON_SET(state_json,'$.id','invalid-uuid') WHERE id=?",
                secondGameId);

        assertThrows(FlywayException.class, flyway::migrate,
                "V5 must fail instead of silently skipping the invalid legacy UUID");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables "
                + "WHERE table_schema=DATABASE() AND table_name='tournament_game_identity'", Integer.class),
                "MariaDB leaves V5's DDL table behind when the backfill fails");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_game_identity", Integer.class),
                "the failed INSERT...SELECT must not leave partial mapping rows");

        jdbc.update("UPDATE game_match SET state_json=JSON_SET(state_json,'$.id',?) WHERE id=?",
                GAME_UUID_SECOND, secondGameId);

        flyway.repair();
        flyway.migrate();
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history "
                        + "WHERE version IN ('5','6','7') AND success=1", Integer.class),
                "V5, V6, and V7 must all succeed after Flyway repair");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_game_identity", Integer.class),
                "both legacy mappings are backfilled after data repair");
        var mapping = jdbc.queryForMap("SELECT challenge_id,public_game_id,game_id "
                + "FROM tournament_game_identity WHERE challenge_id=?", ACTIVE_CHALLENGE);
        Long challengeGameId = jdbc.queryForObject(
                "SELECT game_id FROM tournament_challenge WHERE id=?", Long.class, ACTIVE_CHALLENGE);
        Long publicGameId = jdbc.queryForObject("SELECT id FROM game_match WHERE public_id=?", Long.class, GAME_UUID);
        assertEquals(ACTIVE_CHALLENGE, mapping.get("challenge_id"));
        assertEquals(GAME_UUID, mapping.get("public_game_id"));
        assertEquals(gameId, ((Number) mapping.get("game_id")).longValue());
        assertEquals(gameId, challengeGameId, "challenge link must remain on the mapped game");
        assertEquals(gameId, publicGameId, "public UUID must resolve to the same game row");
        var secondMapping = jdbc.queryForMap("SELECT challenge_id,public_game_id,game_id "
                + "FROM tournament_game_identity WHERE challenge_id=?", ACTIVE_CHALLENGE_SECOND);
        assertEquals(ACTIVE_CHALLENGE_SECOND, secondMapping.get("challenge_id"));
        assertEquals(GAME_UUID_SECOND, secondMapping.get("public_game_id"));
        assertEquals(secondGameId, ((Number) secondMapping.get("game_id")).longValue());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_game_identity WHERE challenge_id=?",
                Integer.class, NULL_GAME_CHALLENGE));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.referential_constraints "
                        + "WHERE constraint_schema=DATABASE() "
                        + "AND constraint_name='fk_tournament_game_identity_match_public_id'",
                Integer.class), "V6's composite game ID/public UUID foreign key must be installed");
        assertEquals(0, flyway.migrate().migrationsExecuted,
                "a subsequent Flyway migrate must be a no-op");
        assertTrue(jdbc.queryForObject("SELECT public_id=JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.id')) "
                + "FROM game_match WHERE id=?", Boolean.class, gameId));
    }

    private static Flyway flyway(String url) {
        return Flyway.configure().dataSource(url, DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load();
    }

    private static void seedTournamentGameAndChallenges() {
        seedTournamentGameAndChallenges(jdbc, GAME_UUID);
    }

    private static void seedTournamentGameAndChallenges(JdbcTemplate target, String gameUuid) {
        target.update("INSERT INTO app_user (nickname) VALUES ('migration-fixture')");
        long userId = target.queryForObject("SELECT id FROM app_user WHERE nickname='migration-fixture'", Long.class);
        target.update("INSERT INTO room (host_user_id,join_code,mode,settings_json) VALUES (?,?, 'ONLINE','{}')",
                userId, UUID.randomUUID().toString().replace("-", "").getBytes(StandardCharsets.US_ASCII));
        long roomId = target.queryForObject("SELECT id FROM room WHERE host_user_id=?", Long.class, userId);
        target.update("INSERT INTO game_match (room_id,round_no,status,rules_json,state_json,started_at) "
                        + "VALUES (?,1,'ACTIVE','{}',JSON_OBJECT('id',?),'2026-12-04 00:00:00'),"
                        + "(?,2,'ACTIVE','{}',JSON_OBJECT('id',?),'2026-12-04 00:00:00')",
                roomId, gameUuid, roomId, GAME_UUID_SECOND);
        Long gameId = target.queryForObject("SELECT id FROM game_match WHERE room_id=? AND round_no=1",
                Long.class, roomId);
        Long secondGameId = target.queryForObject("SELECT id FROM game_match WHERE room_id=? AND round_no=2",
                Long.class, roomId);

        target.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,"
                        + "organizer_token_hash,game_rules_json,game_rules_version) "
                        + "VALUES (?,'V4 legacy mapping',8,'IMMEDIATE','RECRUITING',0,?,'{}',1)",
                TOURNAMENT_ID, "a".repeat(64));
        insertRegistration(target, REGISTRATION_A, 1);
        insertRegistration(target, REGISTRATION_B, 2);
        target.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?,1,'RANDOM_LEAGUE','ACTIVE',2)", TOURNAMENT_ID);
        target.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,status) "
                        + "VALUES (?,1,?,'WAITING'),(?,1,?,'WAITING')",
                TOURNAMENT_ID, REGISTRATION_A, TOURNAMENT_ID, REGISTRATION_B);
        target.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id,"
                        + "opponent_registration_id,status,created_at,expires_at,responded_at,game_id) "
                        + "VALUES (?, ?,1,?,?,'ACTIVE','2026-12-04 00:00:00','2026-12-04 00:10:00',"
                        + "'2026-12-04 00:01:00',?),(?, ?,1,?,?,'PENDING','2026-12-04 00:00:00',"
                        + "'2026-12-04 00:10:00',NULL,NULL)",
                ACTIVE_CHALLENGE, TOURNAMENT_ID, REGISTRATION_A, REGISTRATION_B, gameId,
                NULL_GAME_CHALLENGE, TOURNAMENT_ID, REGISTRATION_A, REGISTRATION_B);
        target.update("INSERT INTO tournament_challenge (id,tournament_id,round_no,challenger_registration_id,"
                        + "opponent_registration_id,status,created_at,expires_at,responded_at,game_id) "
                        + "VALUES (?, ?,1,?,?,'ACTIVE','2026-12-04 00:00:00','2026-12-04 00:10:00',"
                        + "'2026-12-04 00:01:00',?)",
                ACTIVE_CHALLENGE_SECOND, TOURNAMENT_ID, REGISTRATION_A, REGISTRATION_B, secondGameId);
    }

    private static void insertRegistration(JdbcTemplate target, String id, int number) {
        target.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,?,?,?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                id, TOURNAMENT_ID, number, "참가자" + number, String.format("%064x", number));
    }
}
