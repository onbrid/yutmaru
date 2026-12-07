package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.api.GameService;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.MariaDbGameRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.time.ZoneOffset;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** MariaDB coverage for cross-repository bracket creation races and transaction rollback. */
@Testcontainers
class MariaDbTournamentKnockoutConcurrencyIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_knockout_concurrency_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");

    private static DataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateMariaDbSchema() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        dataSource = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void eightConcurrentRequestsAcrossIndependentServicesCreateOnePersistedSemifinalDraw() throws Exception {
        Fixture fixture = completedRoundTwo("concurrent-round-three");
        TournamentService firstService = newService(newDataSource());
        TournamentService secondService = newService(newDataSource());
        int requestCount = 8;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(requestCount);
        try {
            List<java.util.concurrent.Future<RoundResponse>> futures = new ArrayList<>();
            for (int i = 0; i < requestCount; i++) {
                TournamentService caller = i % 2 == 0 ? firstService : secondService;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("round creation race barrier timed out");
                    TournamentViews.BracketRoundCreated result = caller.createNextBracketRound(
                            fixture.tournament().id(), 2, fixture.tournament().organizerToken());
                    TournamentViews.BracketSnapshot snapshot = caller.managerBracket(
                            fixture.tournament().id(), fixture.tournament().organizerToken());
                    return new RoundResponse(result, snapshot);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "all requests must reach the start barrier");
            start.countDown();
            List<RoundResponse> responses = new ArrayList<>();
            for (var future : futures) responses.add(future.get(45, TimeUnit.SECONDS));

            assertEquals(1, responses.stream().filter(response -> !response.result().replayed()).count(),
                    "only the transaction that inserts Round 3 is a non-replay");
            List<String> expectedSlots = slotSignature(responses.get(0).result().matches());
            assertEquals(2, expectedSlots.size(), "four advancing entrants form two semifinal matches");
            for (RoundResponse response : responses) {
                assertEquals(3, response.result().round().roundNo());
                assertEquals(TournamentRound.Type.SEMIFINAL, response.result().round().type());
                assertEquals(expectedSlots, slotSignature(response.result().matches()));
                TournamentViews.BracketRoundSnapshot persisted = roundSnapshot(response.snapshot(), 3);
                assertEquals(TournamentRound.Type.SEMIFINAL, persisted.type());
                assertEquals(expectedSlots, slotSignatureSnapshots(persisted.matches()));
            }

            TournamentRepository verification = newRepository(newDataSource());
            verification.transact(fixture.tournament().id(), tx -> {
                assertNotNull(tx.round(3).orElse(null));
                assertEquals(1, tx.rounds().stream().filter(round -> round.roundNo() == 3).count());
                assertEquals(1, tx.tournamentEvents().stream()
                        .filter(event -> event.action().equals("BRACKET_ROUND_CREATED")
                                && event.entityId().equals("3"))
                        .count());
                assertEquals(expectedSlots, slotSignature(tx.bracketMatches(3)));
                return null;
            });
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void secondRoundThreeMatchInsertConstraintFailureRollsBackAndRetrySucceeds() {
        Fixture fixture = completedRoundTwo("rollback-round-three");
        String failureConstraint = "ck_test_fail_round_three_second_match";
        String tournamentId = fixture.tournament().id();
        jdbc.execute("ALTER TABLE tournament_bracket_match ADD CONSTRAINT " + failureConstraint
                + " CHECK (tournament_id <> '" + tournamentId + "' OR round_no <> 3 OR match_order <> 2)");
        Throwable sqlFailure;
        try {
            RuntimeException failure = assertThrows(RuntimeException.class,
                    () -> newService(newDataSource()).createNextBracketRound(
                            fixture.tournament().id(), 2, fixture.tournament().organizerToken()));
            assertTrue(failure.getMessage().contains("INSERT INTO tournament_bracket_match"),
                    "the rejected statement must be the bracket match INSERT: " + failure.getMessage());
            sqlFailure = failure;
            while (sqlFailure.getCause() != null) sqlFailure = sqlFailure.getCause();
            assertTrue(sqlFailure.getMessage().contains(failureConstraint),
                    "the database must reject the second Round 3 INSERT itself");
        } finally {
            jdbc.execute("ALTER TABLE tournament_bracket_match DROP CONSTRAINT " + failureConstraint);
        }

        TournamentRepository verification = newRepository(newDataSource());
        verification.transact(fixture.tournament().id(), tx -> {
            assertEquals(TournamentRound.Status.ACTIVE, tx.round(2).orElseThrow().status());
            assertTrue(tx.round(3).isEmpty(), "Round 3 header must roll back");
            assertTrue(tx.roundParticipants(3).isEmpty(), "Round 3 participants must roll back");
            assertTrue(tx.bracketMatches(3).isEmpty(), "the first Round 3 match must roll back too");
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_bracket_match "
                    + "WHERE tournament_id=? AND round_no=3", Integer.class, fixture.tournament().id()),
                    "the successful first INSERT must be rolled back with the rejected second INSERT");
            assertEquals(0, tx.tournamentEvents().stream()
                    .filter(event -> event.action().equals("BRACKET_ROUND_CREATED")
                            && event.entityId().equals("3"))
                    .count(), "Round 3 audit event must roll back");
            assertEquals(4, tx.bracketMatches(2).stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.COMPLETED).count());
            assertEquals(4, tx.roundParticipants(2).stream()
                    .filter(participant -> participant.status() == TournamentRoundParticipant.Status.ADVANCED).count());
            return null;
        });

        TournamentViews.BracketRoundCreated retried = newService(newRepository(newDataSource()), newDataSource())
                .createNextBracketRound(fixture.tournament().id(), 2, fixture.tournament().organizerToken());
        assertFalse(retried.replayed());
        assertEquals(3, retried.round().roundNo());
        assertEquals(TournamentRound.Type.SEMIFINAL, retried.round().type());
        assertEquals(2, retried.matches().size());
        verification.transact(fixture.tournament().id(), tx -> {
            assertEquals(TournamentRound.Status.CLOSED, tx.round(2).orElseThrow().status());
            assertEquals(TournamentRound.Type.SEMIFINAL, tx.round(3).orElseThrow().type());
            assertEquals(4, tx.roundParticipants(3).size());
            assertEquals(2, tx.bracketMatches(3).size());
            assertEquals(1, tx.tournamentEvents().stream()
                    .filter(event -> event.action().equals("BRACKET_ROUND_CREATED")
                            && event.entityId().equals("3"))
                    .count());
            return null;
        });
    }

    private Fixture completedRoundTwo(String suffix) {
        TournamentService service = newService(newDataSource());
        TournamentViews.Created tournament = service.create("Knockout concurrency " + suffix, 8,
                ApprovalMode.IMMEDIATE);
        List<String> registrationIds = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            registrationIds.add(service.apply(tournament.id(), "Entrant " + i,
                    capability(tournament.id() + "-entrant-" + i)).registrationId());
        }
        service.startRoundOne(tournament.id(), 8, Instant.now().plusSeconds(3600), tournament.organizerToken());
        TournamentRepository repository = newRepository(newDataSource());
        Instant now = Instant.now();
        repository.transact(tournament.id(), tx -> {
            TournamentRound roundOne = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(roundOne.tournamentId(), roundOne.roundNo(), roundOne.type(),
                    TournamentRound.Status.CLOSED, roundOne.targetQualifiers(), roundOne.deadlineAt(),
                    roundOne.startedAt(), now, roundOne.version() + 1));
            for (String registrationId : registrationIds) {
                TournamentRoundParticipant participant = tx.roundParticipant(1, registrationId).orElseThrow();
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournament.id(), 1, registrationId, 3,
                        TournamentRoundParticipant.Status.QUALIFIED, participant.createdAt(), participant.version() + 1));
            }
            return null;
        });

        TournamentViews.BracketRoundCreated roundTwo = service.createRoundTwoBracket(
                tournament.id(), tournament.organizerToken());
        assertEquals(4, roundTwo.matches().size());
        assertTrue(roundTwo.matches().stream().allMatch(match ->
                match.status() == TournamentBracketMatch.Status.SCHEDULED));

        Map<String, Long> gameIds = new java.util.LinkedHashMap<>();
        for (TournamentBracketMatch match : roundTwo.matches()) {
            TournamentViews.BracketGameStarted game = service.createOrRecoverBracketGame(
                    tournament.id(), 2, match.id(), tournament.organizerToken());
            TournamentBracketMatch active = repository.transact(tournament.id(), tx ->
                    tx.bracketMatch(2, match.id()).orElseThrow());
            String capabilityA = capabilityFor(tournament.id(), active.participantARegistrationId());
            String capabilityB = capabilityFor(tournament.id(), active.participantBRegistrationId());
            service.joinBracketMatch(tournament.id(), 2, match.id(), capabilityA, UUID.randomUUID().toString());
            service.joinBracketMatch(tournament.id(), 2, match.id(), capabilityB, UUID.randomUUID().toString());
            jdbc.update("UPDATE game_match SET started_at=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 MINUTE) "
                    + "WHERE public_id=?", game.publicGameId());

            GameRepository games = new MariaDbGameRepository(new JdbcTemplate(newDataSource()), JSON,
                    new DataSourceTransactionManager(newDataSource()));
            games.mutateTournamentBracketGame(UUID.fromString(match.id()), game.publicGameId(), state -> {
                state.teams.stream().filter(team -> team.id.equals("T1")).findFirst().orElseThrow().rank = 1;
                state.teams.stream().filter(team -> team.id.equals("T2")).findFirst().orElseThrow().rank = 2;
                state.status = "FINISHED";
                state.version++;
                return state;
            });
            Long gameId = jdbc.queryForObject("SELECT id FROM game_match WHERE public_id=?", Long.class,
                    game.publicGameId());
            gameIds.put(match.id(), gameId);
        }
        repository.transact(tournament.id(), tx -> {
            for (TournamentBracketMatch original : roundTwo.matches()) {
                TournamentBracketMatch active = tx.bracketMatch(2, original.id()).orElseThrow();
                assertEquals(TournamentBracketMatch.Status.ACTIVE, active.status());
                String winner = active.participantARegistrationId();
                String loser = active.participantBRegistrationId();
                Long gameVersion = jdbc.queryForObject("SELECT state_version FROM game_match WHERE id=?",
                        Long.class, gameIds.get(active.id()));
                LocalDateTime endedAtValue = jdbc.queryForObject("SELECT ended_at FROM game_match WHERE id=?",
                        LocalDateTime.class, gameIds.get(active.id()));
                assertNotNull(endedAtValue, "finished fixture game must persist ended_at");
                Instant endedAt = endedAtValue.toInstant(ZoneOffset.UTC);
                tx.saveBracketMatch(new TournamentBracketMatch(active.id(), tournament.id(), 2,
                        active.matchOrder(), active.participantARegistrationId(), active.participantBRegistrationId(),
                        TournamentBracketMatch.Status.COMPLETED, winner, loser, active.publicGameId(),
                        gameIds.get(active.id()), gameVersion, endedAt, Instant.now(), active.createdAt(),
                        active.version() + 1));
                for (String registrationId : List.of(winner, loser)) {
                    TournamentRoundParticipant participant = tx.roundParticipant(2, registrationId).orElseThrow();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(tournament.id(), 2, registrationId,
                            participant.wins(), registrationId.equals(winner)
                                    ? TournamentRoundParticipant.Status.ADVANCED
                                    : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                            participant.createdAt(), participant.version() + 1));
                }
            }
            return null;
        });
        TournamentViews.BracketSnapshot persisted = service.managerBracket(
                tournament.id(), tournament.organizerToken());
        TournamentViews.BracketRoundSnapshot savedRoundTwo = roundSnapshot(persisted, 2);
        assertEquals(4, savedRoundTwo.matches().stream()
                .filter(match -> match.status() == TournamentBracketMatch.Status.COMPLETED).count());
        assertEquals(4, savedRoundTwo.participants().stream()
                .filter(participant -> participant.state() == TournamentRoundParticipant.Status.ADVANCED).count());
        return new Fixture(tournament);
    }

    private TournamentService newService(DataSource source) {
        TournamentRepository repository = newRepository(source);
        return newService(repository, source);
    }

    private TournamentService newService(TournamentRepository repository, DataSource source) {
        JdbcTemplate template = new JdbcTemplate(source);
        GameRepository games = new MariaDbGameRepository(template, JSON,
                new DataSourceTransactionManager(source));
        return new TournamentService(repository, games, new GameService(games));
    }

    private TournamentRepository newRepository(DataSource source) {
        return new MariaDbTournamentRepository(new JdbcTemplate(source),
                new DataSourceTransactionManager(source), JSON);
    }

    private String capabilityFor(String tournamentId, String registrationId) {
        Integer participantNumber = jdbc.queryForObject(
                "SELECT participant_number FROM tournament_registration WHERE tournament_id=? AND id=?",
                Integer.class, tournamentId, registrationId);
        return capability(tournamentId + "-entrant-" + (participantNumber - 1));
    }

    private DataSource newDataSource() {
        return new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
    }

    private static List<String> slotSignature(List<TournamentBracketMatch> matches) {
        return matches.stream().sorted(Comparator.comparingInt(TournamentBracketMatch::matchOrder))
                .map(match -> match.matchOrder() + ":" + match.participantARegistrationId() + ">"
                        + match.participantBRegistrationId())
                .toList();
    }

    private static List<String> slotSignatureSnapshots(List<TournamentViews.BracketMatchSnapshot> matches) {
        return matches.stream().sorted(Comparator.comparingInt(TournamentViews.BracketMatchSnapshot::matchOrder))
                .map(match -> match.matchOrder() + ":" + match.participantARegistrationId() + ">"
                        + match.participantBRegistrationId())
                .toList();
    }

    private static TournamentViews.BracketRoundSnapshot roundSnapshot(TournamentViews.BracketSnapshot snapshot,
            int roundNo) {
        return snapshot.rounds().stream().filter(round -> round.roundNo() == roundNo).findFirst().orElseThrow();
    }

    private static String capability(String seed) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private record Fixture(TournamentViews.Created tournament) { }
    private record RoundResponse(TournamentViews.BracketRoundCreated result,
                                 TournamentViews.BracketSnapshot snapshot) { }
}
