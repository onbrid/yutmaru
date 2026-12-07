package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
class TournamentRoundRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>("mariadb:10.11.16")
            .withDatabaseName("yutmaru_tournament_round_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");
    private static JdbcTemplate mariaJdbc;
    private static TournamentRepository mariaRepository;

    @BeforeAll
    static void migrateAndCreateMariaRepository() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DataSource dataSource = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        mariaJdbc = new JdbcTemplate(dataSource);
        mariaRepository = new MariaDbTournamentRepository(mariaJdbc,
                new DataSourceTransactionManager(dataSource), JsonMapper.builder().findAndAddModules().build());
    }

    @Test
    void commitsRoundParticipantsAndChallengeAndReadsThemBack() {
        InMemoryTournamentRepository repository = new InMemoryTournamentRepository();
        String tournamentId = UUID.randomUUID().toString();
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        String challengeId = UUID.randomUUID().toString();

        repository.transact(tournamentId, tx -> {
            tx.saveTournament(tournament(tournamentId));
            tx.saveRegistration(registration(tournamentId, firstId, 1));
            tx.saveRegistration(registration(tournamentId, secondId, 2));
            tx.saveRound(round(tournamentId));
            tx.saveRoundParticipant(participant(tournamentId, firstId));
            tx.saveRoundParticipant(participant(tournamentId, secondId));
            tx.saveChallenge(new TournamentChallenge(challengeId, tournamentId, firstId, secondId,
                    NOW, NOW.plusSeconds(600), null, null, TournamentChallenge.Status.PENDING));
            return null;
        });

        repository.transact(tournamentId, tx -> {
            assertEquals(round(tournamentId), tx.round(1).orElseThrow());
            assertEquals(2, tx.roundParticipants(1).size());
            assertEquals(participant(tournamentId, firstId), tx.roundParticipant(1, firstId).orElseThrow());
            assertEquals(challengeId, tx.challenge(challengeId).orElseThrow().challengeId());
            assertEquals(1, tx.challenges(1).size());
            return null;
        });
    }

    @Test
    void persistsResultLedgerAtomicallyAndRollsBackChallengeAndScoreOnLedgerFailure() {
        String tournamentId = UUID.randomUUID().toString();
        String firstId = UUID.randomUUID().toString(), secondId = UUID.randomUUID().toString();
        String challengeId = UUID.randomUUID().toString(), publicGameId = UUID.randomUUID().toString();
        long gameId = insertFinishedGameMatch(mariaJdbc, publicGameId);
        TournamentChallenge active = challenge(challengeId, tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).accept(secondId, NOW.plusSeconds(3)).activate(gameId);
        mariaRepository.transact(tournamentId, tx -> {
            tx.saveTournament(tournament(tournamentId));
            tx.saveRegistration(registration(tournamentId, firstId, 1));
            tx.saveRegistration(registration(tournamentId, secondId, 2));
            tx.saveRound(round(tournamentId));
            tx.saveRoundParticipant(participant(tournamentId, firstId));
            tx.saveRoundParticipant(participant(tournamentId, secondId));
            tx.saveChallenge(active);
            return null;
        });
        mariaJdbc.update("INSERT INTO tournament_game_identity (challenge_id,public_game_id,game_id) VALUES (?,?,?)",
                challengeId, publicGameId, gameId);
        TournamentMatchGame result = new TournamentMatchGame(challengeId, publicGameId, gameId, tournamentId, 1,
                firstId, secondId, 9, NOW.plusSeconds(90), NOW.plusSeconds(91));

        mariaRepository.transact(tournamentId, tx -> {
            tx.saveMatchGame(result);
            tx.saveChallenge(active.complete());
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, firstId, 1,
                    TournamentRoundParticipant.Status.WAITING, NOW, 1));
            tx.appendEvent(new TournamentEvent(UUID.randomUUID().toString(), tournamentId, NOW, "RESULT",
                    "SYSTEM", "test", "CHALLENGE", challengeId, "ACTIVE", "COMPLETED", "test"));
            return null;
        });
        assertEquals(result, mariaRepository.transact(tournamentId,
                tx -> tx.matchGameByChallengeId(challengeId).orElseThrow()));
        assertEquals(result, mariaRepository.transact(tournamentId,
                tx -> tx.matchGameByGameId(gameId).orElseThrow()));

        String rollbackChallengeId = UUID.randomUUID().toString();
        TournamentChallenge secondActive = challenge(rollbackChallengeId, tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).accept(secondId, NOW.plusSeconds(4)).activate(gameId + 1);
        String wrongPublicId = UUID.randomUUID().toString();
        long wrongGameId = insertFinishedGameMatch(mariaJdbc, wrongPublicId);
        secondActive = new TournamentChallenge(secondActive.challengeId(), tournamentId, firstId, secondId,
                NOW, NOW.plusSeconds(600), secondActive.respondedAt(), wrongGameId, TournamentChallenge.Status.ACTIVE);
        TournamentChallenge finalSecondActive = secondActive;
        mariaRepository.transact(tournamentId, tx -> { tx.saveChallenge(finalSecondActive); return null; });
        mariaJdbc.update("INSERT INTO tournament_game_identity (challenge_id,public_game_id,game_id) VALUES (?,?,?)",
                rollbackChallengeId, wrongPublicId, wrongGameId);
        TournamentMatchGame invalidResult = new TournamentMatchGame(rollbackChallengeId, wrongPublicId, wrongGameId,
                tournamentId, 1, UUID.randomUUID().toString(), firstId, 10, NOW.plusSeconds(95), NOW.plusSeconds(96));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> mariaRepository.transact(tournamentId, tx -> {
            TournamentRoundParticipant first = tx.roundParticipant(1, firstId).orElseThrow();
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, firstId, first.wins() + 1,
                    first.status(), first.createdAt(), first.version() + 1));
            tx.saveChallenge(finalSecondActive.complete());
            tx.appendEvent(new TournamentEvent(UUID.randomUUID().toString(), tournamentId, NOW, "RESULT",
                    "SYSTEM", "test", "CHALLENGE", rollbackChallengeId, "ACTIVE", "COMPLETED", "rollback"));
            tx.saveMatchGame(invalidResult);
            return null;
        }));
        assertEquals(Integer.valueOf(1), mariaRepository.transact(tournamentId, tx -> tx.roundParticipant(1, firstId).orElseThrow().wins()));
        assertEquals(TournamentChallenge.Status.ACTIVE,
                mariaRepository.transact(tournamentId, tx -> tx.challenge(rollbackChallengeId).orElseThrow().status()));
        assertTrue(Boolean.TRUE.equals(mariaRepository.transact(tournamentId,
                tx -> tx.matchGameByChallengeId(rollbackChallengeId).isEmpty())));
        assertEquals(1, mariaJdbc.queryForObject("SELECT COUNT(*) FROM tournament_match_game WHERE tournament_id=?",
                Integer.class, tournamentId));
    }

    @Test
    void resultGameIdLookupAndUniquenessAreGlobalAcrossTournamentAggregates() {
        assertGlobalGameIdUniqueness(new InMemoryTournamentRepository(), false);
        assertGlobalGameIdUniqueness(mariaRepository, true);
    }

    private static void assertGlobalGameIdUniqueness(TournamentRepository repository, boolean maria) {
        String tournamentA = UUID.randomUUID().toString();
        String tournamentB = UUID.randomUUID().toString();
        String a1 = UUID.randomUUID().toString(), a2 = UUID.randomUUID().toString();
        String b1 = UUID.randomUUID().toString(), b2 = UUID.randomUUID().toString();
        String challengeA = UUID.randomUUID().toString(), challengeB = UUID.randomUUID().toString();
        String publicGameId = UUID.randomUUID().toString();
        long gameId = maria ? insertFinishedGameMatch(mariaJdbc, publicGameId) : 987654321L;
        TournamentChallenge activeA = challenge(challengeA, tournamentA, a1, a2,
                TournamentChallenge.Status.PENDING, null, null).accept(a2, NOW).activate(gameId);
        TournamentChallenge activeB = challenge(challengeB, tournamentB, b1, b2,
                TournamentChallenge.Status.PENDING, null, null);
        TournamentMatchGame stored = new TournamentMatchGame(challengeA, publicGameId, gameId, tournamentA, 1,
                a1, a2, 3, NOW.plusSeconds(10), NOW.plusSeconds(11));

        repository.transact(tournamentA, tx -> {
            tx.saveTournament(tournament(tournamentA));
            tx.saveRegistration(registration(tournamentA, a1, 1));
            tx.saveRegistration(registration(tournamentA, a2, 2));
            tx.saveRound(round(tournamentA));
            tx.saveRoundParticipant(participant(tournamentA, a1));
            tx.saveRoundParticipant(participant(tournamentA, a2));
            tx.saveChallenge(activeA);
            return null;
        });
        if (maria) mariaJdbc.update(
                "INSERT INTO tournament_game_identity (challenge_id,public_game_id,game_id) VALUES (?,?,?)",
                challengeA, publicGameId, gameId);
        repository.transact(tournamentA, tx -> { tx.saveMatchGame(stored); return null; });

        repository.transact(tournamentB, tx -> {
            tx.saveTournament(tournament(tournamentB));
            tx.saveRegistration(registration(tournamentB, b1, 1));
            tx.saveRegistration(registration(tournamentB, b2, 2));
            tx.saveRound(round(tournamentB));
            tx.saveRoundParticipant(participant(tournamentB, b1));
            tx.saveRoundParticipant(participant(tournamentB, b2));
            tx.saveChallenge(activeB);
            assertEquals(stored, tx.matchGameByGameId(gameId).orElseThrow());
            TournamentMatchGame conflicting = new TournamentMatchGame(challengeB, publicGameId, gameId,
                    tournamentB, 1, b1, b2, 4, NOW.plusSeconds(20), NOW.plusSeconds(21));
            assertThrows(IllegalStateException.class, () -> tx.saveMatchGame(conflicting));
            return null;
        });
    }

    @Test
    void rollsBackAllRoundStateWhenTransactionFails() {
        InMemoryTournamentRepository repository = new InMemoryTournamentRepository();
        String tournamentId = UUID.randomUUID().toString();
        String registrationId = UUID.randomUUID().toString();
        repository.transact(tournamentId, tx -> {
            tx.saveTournament(tournament(tournamentId));
            tx.saveRegistration(registration(tournamentId, registrationId, 1));
            return null;
        });

        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveRound(round(tournamentId));
            tx.saveRoundParticipant(participant(tournamentId, registrationId));
            throw new IllegalStateException("rollback");
        }));

        repository.transact(tournamentId, tx -> {
            assertTrue(tx.round(1).isEmpty());
            assertTrue(tx.roundParticipants(1).isEmpty());
            assertTrue(tx.challenges(1).isEmpty());
            return null;
        });
    }

    @Test
    void inMemoryResultLedgerRejectsDuplicateChallengeGameAndPublicId() {
        InMemoryTournamentRepository repository = new InMemoryTournamentRepository();
        String tournamentId = UUID.randomUUID().toString();
        String firstId = UUID.randomUUID().toString(), secondId = UUID.randomUUID().toString();
        String firstChallengeId = UUID.randomUUID().toString(), secondChallengeId = UUID.randomUUID().toString();
        String publicGameId = UUID.randomUUID().toString();
        repository.transact(tournamentId, tx -> {
            tx.saveTournament(tournament(tournamentId));
            tx.saveRegistration(registration(tournamentId, firstId, 1));
            tx.saveRegistration(registration(tournamentId, secondId, 2));
            tx.saveRound(round(tournamentId));
            tx.saveRoundParticipant(participant(tournamentId, firstId));
            tx.saveRoundParticipant(participant(tournamentId, secondId));
            tx.saveChallenge(challenge(firstChallengeId, tournamentId, firstId, secondId,
                    TournamentChallenge.Status.PENDING, null, null));
            tx.saveChallenge(challenge(secondChallengeId, tournamentId, firstId, secondId,
                    TournamentChallenge.Status.PENDING, null, null));
            tx.saveMatchGame(new TournamentMatchGame(firstChallengeId, publicGameId, 101, tournamentId, 1,
                    firstId, secondId, 1, NOW, NOW));
            return null;
        });

        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveMatchGame(new TournamentMatchGame(secondChallengeId, UUID.randomUUID().toString(), 101,
                    tournamentId, 1, firstId, secondId, 1, NOW, NOW));
            return null;
        }));
        assertThrows(IllegalStateException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveMatchGame(new TournamentMatchGame(secondChallengeId, publicGameId, 102,
                    tournamentId, 1, firstId, secondId, 1, NOW, NOW));
            return null;
        }));
        assertEquals(Integer.valueOf(1), repository.transact(tournamentId,
                tx -> tx.matchGameByChallengeId(firstChallengeId).isPresent() ? 1 : 0));
        assertTrue(Boolean.TRUE.equals(repository.transact(tournamentId,
                tx -> tx.matchGameByChallengeId(secondChallengeId).isEmpty())));
    }

    @Test
    void rejectsOutOfScopeEntitiesAndNonConfirmedRegistrations() {
        InMemoryTournamentRepository repository = new InMemoryTournamentRepository();
        String tournamentId = UUID.randomUUID().toString();
        String registrationId = UUID.randomUUID().toString();
        repository.transact(tournamentId, tx -> {
            tx.saveTournament(tournament(tournamentId));
            tx.saveRegistration(registration(tournamentId, registrationId, 1));
            tx.saveRound(round(tournamentId));
            return null;
        });

        assertThrows(IllegalArgumentException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveRound(new TournamentRound("other", 2, TournamentRound.Type.KNOCKOUT,
                    TournamentRound.Status.PLANNED, 1, null, null, null, 0));
            return null;
        }));

        assertThrows(IllegalArgumentException.class, () -> repository.transact(tournamentId, tx -> {
            tx.saveRegistration(registration(tournamentId, registrationId, 1).withStatus(RegistrationStatus.WITHDRAWN, null));
            tx.saveRoundParticipant(participant(tournamentId, registrationId));
            return null;
        }));
    }

    @Test
    void mariadbRoundTripsResponseTimesStatusesAndNullableOrRealGameIds() {
        JdbcTemplate jdbc = mariaJdbc;
        TournamentRepository maria = mariaRepository;

        String tournamentId = UUID.randomUUID().toString();
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        String[] ids = new String[8];
        for (int i = 0; i < ids.length; i++) ids[i] = UUID.randomUUID().toString();
        long activeGameId = insertGameMatch(jdbc);
        long completedGameId = insertGameMatch(jdbc);

        TournamentChallenge pending = challenge(ids[0], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null);
        TournamentChallenge accepted = challenge(ids[1], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).accept(secondId, NOW.plusSeconds(5));
        TournamentChallenge active = challenge(ids[2], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).accept(secondId, NOW.plusSeconds(6)).activate(activeGameId);
        TournamentChallenge completed = challenge(ids[3], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).accept(secondId, NOW.plusSeconds(7))
                .activate(completedGameId).complete();
        TournamentChallenge declined = challenge(ids[4], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).decline(secondId, NOW.plusSeconds(8));
        TournamentChallenge cancelled = challenge(ids[5], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).cancel(firstId, NOW.plusSeconds(9));
        TournamentChallenge expired = challenge(ids[6], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).expire(NOW.plusSeconds(600));
        TournamentChallenge closed = challenge(ids[7], tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null).cancelByRoundClose(NOW.plusSeconds(10));
        var expected = java.util.List.of(pending, accepted, active, completed, declined, cancelled, expired, closed);

        maria.transact(tournamentId, tx -> {
            tx.saveTournament(tournament(tournamentId));
            tx.saveRegistration(registration(tournamentId, firstId, 1));
            tx.saveRegistration(registration(tournamentId, secondId, 2));
            tx.saveRound(round(tournamentId));
            tx.saveRoundParticipant(participant(tournamentId, firstId));
            tx.saveRoundParticipant(participant(tournamentId, secondId));
            expected.forEach(tx::saveChallenge);
            return null;
        });

        var actual = maria.transact(tournamentId, tx -> tx.challenges(1));
        assertEquals(java.util.Set.copyOf(expected), java.util.Set.copyOf(actual));
        var actualById = actual.stream().collect(java.util.stream.Collectors.toMap(
                TournamentChallenge::challengeId, challenge -> challenge));
        assertEquals(NOW.plusSeconds(5), actualById.get(ids[1]).respondedAt());
        assertNull(actualById.get(ids[1]).gameId(), "accepted challenge remains recoverable before a game is attached");
        assertEquals(activeGameId, actualById.get(ids[2]).gameId());
        assertEquals(completedGameId, actualById.get(ids[3]).gameId());
        assertNull(actualById.get(ids[0]).respondedAt());
        assertNull(actualById.get(ids[0]).gameId());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_challenge WHERE status='ACTIVE' AND game_id=?",
                Integer.class, activeGameId));
    }

    @Test
    void mariaRejectsCrossTournamentSaveAndLeavesBothRowsUnchanged() {
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        mariaRepository.transact(firstId, tx -> { tx.saveTournament(tournament(firstId, "First original")); return null; });
        mariaRepository.transact(secondId, tx -> { tx.saveTournament(tournament(secondId, "Second original")); return null; });

        assertThrows(IllegalArgumentException.class, () -> mariaRepository.transact(firstId, tx -> {
            tx.saveTournament(tournament(firstId, "First attempted change"));
            tx.saveTournament(tournament(secondId, "Cross-aggregate overwrite"));
            return null;
        }));

        assertEquals("First original", mariaRepository.transact(firstId, tx -> tx.tournament().orElseThrow().title()));
        assertEquals("Second original", mariaRepository.transact(secondId, tx -> tx.tournament().orElseThrow().title()));
    }

    @Test
    void mariaRollsBackTournamentRegistrationsRoundAndParticipantsWhenChallengeGameForeignKeyFails() {
        String tournamentId = UUID.randomUUID().toString();
        String firstId = UUID.randomUUID().toString();
        String secondId = UUID.randomUUID().toString();
        String challengeId = UUID.randomUUID().toString();
        long nonexistentGameId = Long.MAX_VALUE;
        TournamentChallenge activeChallenge = challenge(challengeId, tournamentId, firstId, secondId,
                TournamentChallenge.Status.PENDING, null, null)
                .accept(secondId, NOW.plusSeconds(5))
                .activate(nonexistentGameId);

        assertEquals(TournamentChallenge.Status.ACTIVE, activeChallenge.status());
        assertEquals(NOW.plusSeconds(5), activeChallenge.respondedAt());
        assertEquals(nonexistentGameId, activeChallenge.gameId());

        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> mariaRepository.transact(tournamentId, tx -> {
                    tx.saveTournament(tournament(tournamentId));
                    tx.saveRegistration(registration(tournamentId, firstId, 1));
                    tx.saveRegistration(registration(tournamentId, secondId, 2));
                    tx.saveRound(round(tournamentId));
                    tx.saveRoundParticipant(participant(tournamentId, firstId));
                    tx.saveRoundParticipant(participant(tournamentId, secondId));
                    tx.saveChallenge(activeChallenge);
                    return null;
                }));

        assertEquals(0, mariaJdbc.queryForObject("SELECT COUNT(*) FROM tournament WHERE id=?", Integer.class, tournamentId));
        assertEquals(0, mariaJdbc.queryForObject("SELECT COUNT(*) FROM tournament_registration WHERE tournament_id=?",
                Integer.class, tournamentId));
        assertEquals(0, mariaJdbc.queryForObject("SELECT COUNT(*) FROM tournament_round WHERE tournament_id=?",
                Integer.class, tournamentId));
        assertEquals(0, mariaJdbc.queryForObject("SELECT COUNT(*) FROM tournament_round_participant WHERE tournament_id=?",
                Integer.class, tournamentId));
        assertEquals(0, mariaJdbc.queryForObject("SELECT COUNT(*) FROM tournament_challenge WHERE tournament_id=?",
                Integer.class, tournamentId));
    }

    private static Tournament tournament(String id) {
        return tournament(id, "Cup");
    }

    private static Tournament tournament(String id, String title) {
        return new Tournament(id, title, 8, ApprovalMode.IMMEDIATE, TournamentStatus.RECRUITING,
                false, "manager-hash", NOW, 0, TournamentRules.defaults());
    }

    private static TournamentRegistration registration(String tournamentId, String id, int number) {
        return new TournamentRegistration(id, tournamentId, number, "Player " + number, "token-hash-" + number,
                RegistrationStatus.CONFIRMED, NOW, null, null);
    }

    private static TournamentRound round(String tournamentId) {
        return new TournamentRound(tournamentId, 1, TournamentRound.Type.RANDOM_LEAGUE,
                TournamentRound.Status.ACTIVE, 4, NOW.plusSeconds(3600), NOW, null, 0);
    }

    private static TournamentRoundParticipant participant(String tournamentId, String registrationId) {
        return new TournamentRoundParticipant(tournamentId, 1, registrationId, 0,
                TournamentRoundParticipant.Status.WAITING, NOW, 0);
    }

    private static TournamentChallenge challenge(String id, String tournamentId, String firstId, String secondId,
                                                   TournamentChallenge.Status status, Instant respondedAt, Long gameId) {
        return new TournamentChallenge(id, tournamentId, firstId, secondId, NOW, NOW.plusSeconds(600),
                respondedAt, gameId, status);
    }

    private static long insertGameMatch(JdbcTemplate jdbc) {
        return insertFinishedGameMatch(jdbc, UUID.randomUUID().toString());
    }

    private static long insertFinishedGameMatch(JdbcTemplate jdbc, String publicGameId) {
        var userKey = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("INSERT INTO app_user (nickname) VALUES (?)", Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, "rt-" + UUID.randomUUID().toString().substring(0, 8));
            return statement;
        }, userKey);
        long userId = userKey.getKey().longValue();
        jdbc.update("INSERT INTO room (host_user_id,join_code,mode,settings_json) VALUES (?,?, 'ONLINE','{}')",
                userId, UUID.randomUUID().toString().replace("-", "").getBytes(StandardCharsets.US_ASCII));
        long roomId = jdbc.queryForObject("SELECT id FROM room WHERE host_user_id=? ORDER BY id DESC LIMIT 1", Long.class, userId);
        var gameKey = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("INSERT INTO game_match "
                    + "(public_id,room_id,round_no,status,rules_json,state_json,started_at,ended_at) "
                    + "VALUES (?,?,1,'FINISHED','{}',?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, publicGameId);
            statement.setLong(2, roomId);
            statement.setString(3, "{\"id\":\"" + publicGameId + "\",\"status\":\"FINISHED\"}");
            statement.setObject(4, java.time.LocalDateTime.ofInstant(NOW, java.time.ZoneOffset.UTC));
            statement.setObject(5, java.time.LocalDateTime.ofInstant(NOW.plusSeconds(60), java.time.ZoneOffset.UTC));
            return statement;
        }, gameKey);
        return jdbc.queryForObject("SELECT id FROM game_match WHERE public_id=?", Long.class, publicGameId);
    }
}
