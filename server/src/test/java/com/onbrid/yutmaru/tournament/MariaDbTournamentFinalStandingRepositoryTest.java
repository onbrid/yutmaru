package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentFinalStandingRepositoryTest {
    private static final String IMAGE = "mariadb:10.11.16";
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_standing_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;
    private static MariaDbTournamentRepository repository;
    private String tournamentId;
    private String participant;

    @BeforeAll static void migrateAndCreateRepository() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        var source = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(source);
        repository = new MariaDbTournamentRepository(jdbc, new DataSourceTransactionManager(source), new ObjectMapper());
    }

    @BeforeEach void createExistingRows() {
        tournamentId = UUID.randomUUID().toString();
        participant = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,"
                        + "organizer_token_hash,game_rules_json,game_rules_version) "
                        + "VALUES (?, 'Standing', 4, 'IMMEDIATE', 'REGISTRATION_CLOSED', 1, ?, '{}', 1)",
                tournamentId, "a".repeat(64));
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,1,'P1',?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                participant, tournamentId, "b".repeat(64));
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                + "VALUES (?,1,'RANDOM_LEAGUE','CLOSED',1)", tournamentId);
        jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,wins,status) "
                + "VALUES (?,1,?,2,'ELIMINATED')", tournamentId, participant);
    }

    @Test void persistsReloadsNullableRankPreservesExistingRowsAndRollsBack() {
        var standing = new TournamentFinalStanding(tournamentId, participant, null, 2, 1, null);
        repository.transact(tournamentId, tx -> { tx.saveFinalStanding(standing); return null; });
        assertEquals(standing, repository.transact(tournamentId, tx -> tx.finalStanding(participant).orElseThrow()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_registration WHERE tournament_id=?",
                Integer.class, tournamentId));

        String anotherId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,2,'P2',?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                anotherId, tournamentId, "c".repeat(64));
        jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,wins,status) "
                + "VALUES (?,1,?,3,'QUALIFIED')", tournamentId, anotherId);
        repository.transact(tournamentId, tx -> {
            tx.saveFinalStanding(new TournamentFinalStanding(tournamentId, anotherId, 1, 3, null, null));
            return null;
        });
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveFinalStanding(new TournamentFinalStanding(tournamentId, anotherId, 2, 3, null, null));
            throw new IllegalStateException("rollback");
        }));
        assertEquals(1, repository.transact(tournamentId,
                tx -> tx.finalStanding(anotherId).orElseThrow().finalRank()).intValue());
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_final_standing SET final_rank=1, "
                + "elimination_round_no=NULL, elimination_match_id=NULL "
                + "WHERE tournament_id=? AND registration_id=?", tournamentId, participant));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_final_standing SET final_rank=NULL, "
                + "elimination_round_no=1 WHERE tournament_id=? AND registration_id=?", tournamentId, anotherId));
        String duplicateRankId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,3,'P3',?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                duplicateRankId, tournamentId, "d".repeat(64));
        jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,wins,status) "
                + "VALUES (?,1,?,3,'QUALIFIED')", tournamentId, duplicateRankId);
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_final_standing "
                        + "(tournament_id,registration_id,final_rank,round_one_wins) VALUES (?,?,1,3)",
                tournamentId, duplicateRankId));

        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_final_standing "
                        + "(tournament_id,registration_id,final_rank,round_one_wins,elimination_round_no) "
                        + "VALUES (?,?,5,2,1)", tournamentId, participant));
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_final_standing "
                        + "(tournament_id,registration_id,final_rank,round_one_wins,elimination_round_no) "
                        + "VALUES (?,?,NULL,2,2)", tournamentId, participant));
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_final_standing "
                        + "(tournament_id,registration_id,final_rank,round_one_wins,elimination_round_no) "
                        + "VALUES (?,?,NULL,9,1)", tournamentId, participant));
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_final_standing "
                        + "(tournament_id,registration_id,final_rank,round_one_wins) VALUES (?,?,1,2)",
                tournamentId, UUID.randomUUID().toString()));
        assertEquals("11", Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().info().current().getVersion().getVersion());
    }
}
