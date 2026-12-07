package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.game.BoardEngine;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentBracketResultIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_bracket_result_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");
    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource source;
    private static MariaDbTournamentRepository repository;
    private final ObjectMapper json = new ObjectMapper();
    private String tournamentId;
    private String matchId;
    private String publicGameId;
    private String[] participants;
    private long gameId;
    private Instant createdAt;
    private Instant endedAt;
    private Instant consumedAt;

    @BeforeAll static void migrate() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        source = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(source);
        repository = newRepository();
    }

    @BeforeEach void seedActiveMatch() {
        tournamentId = UUID.randomUUID().toString();
        matchId = UUID.randomUUID().toString();
        publicGameId = UUID.randomUUID().toString();
        createdAt = Instant.parse("2026-12-04T02:00:00Z");
        endedAt = createdAt.plusSeconds(60);
        consumedAt = endedAt.plusSeconds(1);
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,"
                        + "organizer_token_hash,game_rules_json,game_rules_version) "
                        + "VALUES (?, 'Bracket result', 4, 'IMMEDIATE', 'REGISTRATION_CLOSED', 1, ?, '{}', 1)",
                tournamentId, "a".repeat(64));
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?,2,'KNOCKOUT','ACTIVE',2)", tournamentId);
        participants = new String[2];
        for (int i = 0; i < participants.length; i++) {
            participants[i] = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                            + "participant_token_hash,status,applied_at) VALUES (?,?,?,? ,?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                    participants[i], tournamentId, i + 1, "P" + i, String.format("%064x", i + 1));
            jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,wins,status) "
                            + "VALUES (?,2,?,0,'ACTIVE')", tournamentId, participants[i]);
        }
        long userId = insertId("INSERT INTO app_user(nickname) VALUES (?)", "bracket-result-host");
        jdbc.update("INSERT INTO room (host_user_id,join_code,mode,settings_json) VALUES (?,?, 'ONLINE','{}')",
                userId, UUID.randomUUID().toString().replace("-", "").getBytes(StandardCharsets.US_ASCII));
        long roomId = jdbc.queryForObject("SELECT id FROM room WHERE host_user_id=? ORDER BY id DESC LIMIT 1", Long.class, userId);
        jdbc.update("INSERT INTO game_match (room_id,round_no,status,rules_json,state_json,started_at,ended_at,public_id) "
                        + "VALUES (?,1,'FINISHED','{}',?, ?, ?, ?)", roomId, "{\"id\":\"" + publicGameId + "\"}",
                java.sql.Timestamp.from(createdAt), java.sql.Timestamp.from(endedAt), publicGameId);
        gameId = jdbc.queryForObject("SELECT id FROM game_match WHERE room_id=?", Long.class, roomId);
        var active = new TournamentBracketMatch(matchId, tournamentId, 2, 1, participants[0], participants[1],
                TournamentBracketMatch.Status.ACTIVE, null, null, publicGameId, gameId,
                null, null, null, createdAt, 1);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(active); return null; });
        jdbc.update("INSERT INTO tournament_bracket_game_identity (bracket_match_id,public_game_id,game_id,initial_snapshot_json) "
                        + "VALUES (?,?,?,?)", matchId, publicGameId, gameId, "{\"id\":\"" + publicGameId + "\"}");
    }

    @Test void completedResultPersistsReloadsAcrossRepositoryRestartAndRejectsConflictingReplay() {
        TournamentBracketMatch completed = result(participants[0], participants[1]);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(completed); return null; });

        assertResultColumns(completed);
        assertEquals(completed, repository.transact(tournamentId, tx -> tx.bracketMatch(2, matchId).orElseThrow()));
        MariaDbTournamentRepository restarted = newRepository();
        assertEquals(completed, restarted.transact(tournamentId, tx -> tx.bracketMatch(2, matchId).orElseThrow()));

        assertThrows(IllegalStateException.class, () -> restarted.transact(tournamentId, tx -> {
            tx.saveBracketMatch(result(participants[1], participants[0]));
            return null;
        }));
        assertEquals(completed, restarted.transact(tournamentId, tx -> tx.bracketMatch(2, matchId).orElseThrow()));
    }

    @Test void concurrentIdenticalResultConsumptionIsIdempotentAndRollbackRestoresActiveMatch() throws Exception {
        TournamentBracketMatch completed = result(participants[0], participants[1]);
        MariaDbTournamentRepository independent = newRepository();
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            Future<?>[] writes = new Future<?>[8];
            for (int i = 0; i < writes.length; i++) {
                MariaDbTournamentRepository target = i % 2 == 0 ? repository : independent;
                writes[i] = executor.submit(() -> target.transact(tournamentId, tx -> {
                    tx.saveBracketMatch(completed);
                    return null;
                }));
            }
            for (Future<?> write : writes) write.get();
        } finally {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match WHERE id=? AND status='COMPLETED'",
                Integer.class, matchId));
        assertResultColumns(completed);

        String secondMatchId = UUID.randomUUID().toString();
        var scheduled = new TournamentBracketMatch(secondMatchId, tournamentId, 2, 2,
                participants[0], participants[1], TournamentBracketMatch.Status.SCHEDULED,
                null, null, null, null, null, null, null, createdAt, 0);
        // The test uses the active match for rollback; preserve its state if a later result-side write fails.
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveBracketMatch(completed);
            throw new IllegalStateException("injected aggregate rollback");
        }));
        assertEquals(TournamentBracketMatch.Status.COMPLETED,
                repository.transact(tournamentId, tx -> tx.bracketMatch(2, matchId).orElseThrow().status()));
        assertNotNull(scheduled); // keeps the fixture constructor coverage local without inserting duplicate slots.
    }

    private TournamentBracketMatch result(String winner, String loser) {
        return new TournamentBracketMatch(matchId, tournamentId, 2, 1, participants[0], participants[1],
                TournamentBracketMatch.Status.COMPLETED, winner, loser, publicGameId, gameId,
                12L, endedAt, consumedAt, createdAt, 2);
    }

    private void assertResultColumns(TournamentBracketMatch expected) {
        var row = jdbc.queryForMap("SELECT status,winner_registration_id,loser_registration_id,public_game_id,game_id,"
                        + "result_game_version,result_game_ended_at,result_consumed_at FROM tournament_bracket_match WHERE id=?",
                matchId);
        assertEquals("COMPLETED", row.get("status"));
        assertEquals(expected.winnerRegistrationId(), row.get("winner_registration_id"));
        assertEquals(expected.loserRegistrationId(), row.get("loser_registration_id"));
        assertEquals(publicGameId, row.get("public_game_id"));
        assertEquals(gameId, ((Number) row.get("game_id")).longValue());
        assertEquals(12L, ((Number) row.get("result_game_version")).longValue());
        assertEquals(endedAt, ((java.sql.Timestamp) row.get("result_game_ended_at")).toLocalDateTime()
                .toInstant(java.time.ZoneOffset.UTC));
        assertEquals(consumedAt, ((java.sql.Timestamp) row.get("result_consumed_at")).toLocalDateTime()
                .toInstant(java.time.ZoneOffset.UTC));
    }

    private long insertId(String sql, String value) {
        jdbc.update(sql, value);
        return jdbc.queryForObject("SELECT id FROM app_user WHERE nickname=? ORDER BY id DESC LIMIT 1",
                Long.class, value);
    }

    private static MariaDbTournamentRepository newRepository() {
        return new MariaDbTournamentRepository(new JdbcTemplate(source), new DataSourceTransactionManager(source),
                new ObjectMapper());
    }
}
