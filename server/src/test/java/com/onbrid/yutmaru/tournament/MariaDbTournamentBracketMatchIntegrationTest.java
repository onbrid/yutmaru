package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.ObjectMapper;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentBracketMatchIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_bracket_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;
    private static MariaDbTournamentRepository repository;
    private String tournamentId;
    private String[] participants;

    @BeforeAll static void migrateAndCreateRepository() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        var source = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(source);
        repository = new MariaDbTournamentRepository(jdbc, new DataSourceTransactionManager(source), new ObjectMapper());
    }

    @BeforeEach void createRoundAndParticipants() {
        tournamentId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament (id,title,capacity,approval_mode,status,manually_closed,"
                        + "organizer_token_hash,game_rules_json,game_rules_version) "
                        + "VALUES (?, 'Bracket', 4, 'IMMEDIATE', 'REGISTRATION_CLOSED', 1, ?, '{}', 1)",
                tournamentId, "a".repeat(64));
        jdbc.update("INSERT INTO tournament_round (tournament_id,round_no,round_type,status,target_qualifiers) "
                        + "VALUES (?,2,'KNOCKOUT','PLANNED',2)", tournamentId);
        participants = new String[4];
        for (int i = 0; i < participants.length; i++) {
            participants[i] = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                            + "participant_token_hash,status,applied_at) VALUES (?,?,?,? ,?,'CONFIRMED',CURRENT_TIMESTAMP(6))",
                    participants[i], tournamentId, i + 1, "P" + i, String.format("%064x", i + 1));
            jdbc.update("INSERT INTO tournament_round_participant (tournament_id,round_no,registration_id,wins,status) "
                            + "VALUES (?,2,?,0,'ADVANCED')", tournamentId, participants[i]);
        }
    }

    @Test void persistsReloadsAndRollsBackMatchesAndAppliesCurrentBracketSchema() {
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                + "AND table_name IN ('tournament_bracket_match','tournament_bracket_match_slot')", Integer.class));
        var match = scheduled(1, participants[0], participants[1]);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(match); return null; });
        assertEquals(match, repository.transact(tournamentId, tx -> tx.bracketMatch(2, match.id()).orElseThrow()));
        assertEquals(java.util.List.of(match), repository.transact(tournamentId, tx -> tx.bracketMatches(2)));

        String rollbackId = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveBracketMatch(scheduledWithId(rollbackId, 2, participants[2], participants[3]));
            throw new IllegalStateException("rollback transaction");
        }));
        boolean absentAfterRollback = repository.transact(tournamentId, tx -> tx.bracketMatch(2, rollbackId).isEmpty());
        assertTrue(absentAfterRollback);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match WHERE tournament_id=?",
                Integer.class, tournamentId));
        assertEquals("11", Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().info().current().getVersion().getVersion());
    }

    @Test void databaseRejectsDuplicateMatchOrderAndParticipantAcrossSlots() {
        var first = scheduled(1, participants[0], participants[1]);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(first); return null; });
        assertThrows(DataAccessException.class, () -> insertBareMatch(UUID.randomUUID().toString(), 1));

        String secondId = UUID.randomUUID().toString();
        insertBareMatch(secondId, 2);
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_bracket_match_slot "
                        + "(tournament_id,round_no,match_id,slot_no,registration_id) VALUES (?,2,?,1,?)",
                tournamentId, secondId, participants[1]));
    }

    @Test void databaseChecksActiveAndCompletedRequireGameAndConsumedSnapshot() {
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_bracket_match "
                        + "(id,tournament_id,round_no,match_order,status,created_at) VALUES (?,?,2,1,'ACTIVE',CURRENT_TIMESTAMP(6))",
                UUID.randomUUID().toString(), tournamentId));
        assertThrows(DataAccessException.class, () -> jdbc.update("INSERT INTO tournament_bracket_match "
                        + "(id,tournament_id,round_no,match_order,status,winner_registration_id,loser_registration_id,created_at) "
                        + "VALUES (?,?,2,1,'COMPLETED',?,?,CURRENT_TIMESTAMP(6))",
                UUID.randomUUID().toString(), tournamentId, participants[0], participants[1]));
    }

    @Test void byeIsStoredWithExactlyOneSlotAndRejectsTwoParticipantSlots() {
        var bye = new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId, 2, 1,
                participants[0], null, TournamentBracketMatch.Status.BYE, participants[0], null,
                null, null, null, null, null, Instant.parse("2026-12-04T00:00:00Z"), 0);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(bye); return null; });
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(bye); return null; });
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match_slot WHERE match_id=?",
                Integer.class, bye.id()));
        assertEquals(bye, repository.transact(tournamentId, tx -> tx.bracketMatch(2, bye.id()).orElseThrow()));
        assertEquals("BYE", jdbc.queryForObject("SELECT status FROM tournament_bracket_match WHERE id=?",
                String.class, bye.id()));
        assertEquals(participants[0], jdbc.queryForObject("SELECT registration_id FROM tournament_bracket_match_slot "
                + "WHERE match_id=?", String.class, bye.id()));
        var changedBye = new TournamentBracketMatch(bye.id(), tournamentId, 2, 1,
                null, participants[1], TournamentBracketMatch.Status.BYE, participants[1], null,
                null, null, null, null, null, bye.createdAt(), bye.version() + 1);
        assertThrows(IllegalStateException.class,
                () -> repository.transact(tournamentId, tx -> { tx.saveBracketMatch(changedBye); return null; }));
        assertEquals(participants[0], jdbc.queryForObject("SELECT winner_registration_id "
                + "FROM tournament_bracket_match WHERE id=?", String.class, bye.id()));
        assertEquals(participants[0], jdbc.queryForObject("SELECT registration_id FROM tournament_bracket_match_slot "
                + "WHERE match_id=?", String.class, bye.id()));
        assertThrows(IllegalArgumentException.class, () -> new TournamentBracketMatch(UUID.randomUUID().toString(),
                tournamentId, 2, 2, participants[1], participants[2], TournamentBracketMatch.Status.BYE,
                participants[1], null, null, null, null, null, null, Instant.now(), 0));
    }

    @Test void cancelledMatchWithOneSlotCanBeSafelyEstablishedAsBye() {
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        String id = UUID.randomUUID().toString();
        var cancelled = new TournamentBracketMatch(id, tournamentId, 2, 1, participants[0], null,
                TournamentBracketMatch.Status.CANCELLED, null, null, null, null,
                null, null, null, now, 0);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(cancelled); return null; });

        var bye = new TournamentBracketMatch(id, tournamentId, 2, 1, participants[0], null,
                TournamentBracketMatch.Status.BYE, participants[0], null, null, null,
                null, null, null, now, 1);
        repository.transact(tournamentId, tx -> { tx.saveBracketMatch(bye); return null; });

        assertEquals(bye, repository.transact(tournamentId, tx -> tx.bracketMatch(2, id).orElseThrow()));
        assertEquals("BYE", jdbc.queryForObject("SELECT status FROM tournament_bracket_match WHERE id=?", String.class, id));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match_slot WHERE match_id=?", Integer.class, id));
        assertEquals(participants[0], jdbc.queryForObject("SELECT registration_id FROM tournament_bracket_match_slot "
                + "WHERE match_id=?", String.class, id));
    }

    @Test void databaseRejectsByeWithoutExactlyOneMatchingSlot() {
        String zeroSlots = insertCancelledParent(1);
        assertThrows(DataAccessException.class, () -> promoteToBye(zeroSlots, participants[0]));

        String twoSlots = insertCancelledParent(2);
        insertSlot(twoSlots, 1, participants[0]);
        insertSlot(twoSlots, 2, participants[1]);
        assertThrows(DataAccessException.class, () -> promoteToBye(twoSlots, participants[0]));
        jdbc.update("DELETE FROM tournament_bracket_match_slot WHERE match_id=?", twoSlots);

        String wrongWinner = insertCancelledParent(3);
        insertSlot(wrongWinner, 1, participants[0]);
        assertThrows(DataAccessException.class, () -> promoteToBye(wrongWinner, participants[1]));

        String validBye = insertCancelledParent(4);
        insertSlot(validBye, 1, participants[2]);
        promoteToBye(validBye, participants[2]);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match_slot WHERE match_id=?",
                Integer.class, validBye));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_bracket_match "
                        + "SET status='CANCELLED',winner_registration_id=NULL WHERE id=?", validBye));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_bracket_match "
                        + "SET match_order=99 WHERE id=?", validBye));
        assertEquals("BYE", jdbc.queryForObject("SELECT status FROM tournament_bracket_match WHERE id=?",
                String.class, validBye));
        assertEquals(4, jdbc.queryForObject("SELECT match_order FROM tournament_bracket_match WHERE id=?",
                Integer.class, validBye));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match_slot WHERE match_id=?",
                Integer.class, validBye));
        assertThrows(DataAccessException.class, () -> insertSlot(validBye, 2, participants[3]));
        assertThrows(DataAccessException.class, () -> jdbc.update("DELETE FROM tournament_bracket_match_slot WHERE match_id=?",
                validBye));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_bracket_match_slot "
                        + "SET registration_id=? WHERE match_id=?", participants[3], validBye));
    }

    @Test void databaseRejectsMovingAnotherMatchSlotIntoEstablishedBye() {
        String byeMatch = insertCancelledParent(1);
        insertSlot(byeMatch, 1, participants[0]);
        promoteToBye(byeMatch, participants[0]);

        String sourceMatch = insertCancelledParent(2);
        insertSlot(sourceMatch, 1, participants[1]);
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_bracket_match_slot "
                        + "SET match_id=?,slot_no=2 WHERE match_id=? AND slot_no=1", byeMatch, sourceMatch));
        assertThrows(DataAccessException.class, () -> jdbc.update("UPDATE tournament_bracket_match_slot "
                        + "SET match_id=?,slot_no=2 WHERE match_id=? AND slot_no=1", sourceMatch, byeMatch));

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match_slot WHERE match_id=?",
                Integer.class, byeMatch));
        assertEquals(participants[0], jdbc.queryForObject("SELECT registration_id FROM tournament_bracket_match_slot "
                + "WHERE match_id=?", String.class, byeMatch));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match_slot WHERE match_id=?",
                Integer.class, sourceMatch));
        assertEquals(participants[1], jdbc.queryForObject("SELECT registration_id FROM tournament_bracket_match_slot "
                + "WHERE match_id=?", String.class, sourceMatch));
    }

    private TournamentBracketMatch scheduled(int order, String first, String second) {
        return scheduledWithId(UUID.randomUUID().toString(), order, first, second);
    }

    private TournamentBracketMatch scheduledWithId(String id, int order, String first, String second) {
        return new TournamentBracketMatch(id, tournamentId, 2, order, first, second,
                TournamentBracketMatch.Status.SCHEDULED, null, null, null, null,
                null, null, null, Instant.parse("2026-12-04T00:00:00Z"), 0);
    }

    private void insertBareMatch(String id, int order) {
        jdbc.update("INSERT INTO tournament_bracket_match (id,tournament_id,round_no,match_order,status,created_at) "
                        + "VALUES (?,?,2,?,'SCHEDULED',CURRENT_TIMESTAMP(6))", id, tournamentId, order);
    }

    private String insertCancelledParent(int order) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament_bracket_match (id,tournament_id,round_no,match_order,status,created_at) "
                        + "VALUES (?,?,2,?,'CANCELLED',CURRENT_TIMESTAMP(6))", id, tournamentId, order);
        return id;
    }

    private void insertSlot(String matchId, int slot, String registrationId) {
        jdbc.update("INSERT INTO tournament_bracket_match_slot "
                        + "(tournament_id,round_no,match_id,slot_no,registration_id) VALUES (?,2,?,?,?)",
                tournamentId, matchId, slot, registrationId);
    }

    private void promoteToBye(String matchId, String winnerId) {
        jdbc.update("UPDATE tournament_bracket_match SET status='BYE',winner_registration_id=? "
                        + "WHERE id=? AND tournament_id=?", winnerId, matchId, tournamentId);
    }
}
