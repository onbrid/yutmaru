package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.api.GameService;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.MariaDbGameRepository;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.Connection;
import java.lang.reflect.InvocationTargetException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
class MariaDbTournamentBracketResultServiceIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_bracket_result_service_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;
    private static DataSource dataSource;
    private static TournamentRepository repository;
    private static GameRepository games;
    private static TournamentService service;

    @BeforeAll
    static void migrateAndCreateServices() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        dataSource = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        repository = new MariaDbTournamentRepository(jdbc, new DataSourceTransactionManager(dataSource), JSON);
        games = new MariaDbGameRepository(jdbc, JSON, new DataSourceTransactionManager(dataSource));
        service = new TournamentService(repository, games, new GameService(games));
    }

    @Test
    void resultConsumptionIsAtomicIdempotentAcrossConcurrentServicesAndRestart() throws Exception {
        Fixture fixture = activeFinishedFixture("concurrent-replay");
        DataSource secondDataSource = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        TournamentService secondService = newService(secondDataSource);
        int requests = 8;
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(requests);
        try {
            var calls = new java.util.ArrayList<java.util.concurrent.Future<TournamentBracketMatch>>();
            for (int i = 0; i < requests; i++) {
                TournamentService caller = i % 2 == 0 ? service : secondService;
                String capability = i % 2 == 0 ? fixture.capabilityA() : fixture.capabilityB();
                calls.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("result race barrier timed out");
                    return caller.consumeBracketMatchResult(fixture.tournamentId(), 2, fixture.match().id(), capability);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            java.util.List<TournamentBracketMatch> outcomes = new java.util.ArrayList<>();
            for (var call : calls) outcomes.add(call.get(30, TimeUnit.SECONDS));

            TournamentBracketMatch completed = outcomes.get(0);
            assertEquals(TournamentBracketMatch.Status.COMPLETED, completed.status());
            assertEquals(fixture.match().participantBRegistrationId(), completed.winnerRegistrationId());
            assertEquals(fixture.match().participantARegistrationId(), completed.loserRegistrationId());
            TournamentBracketMatch persistedResult = canonical(completed);
            assertTrue(outcomes.stream().map(MariaDbTournamentBracketResultServiceIntegrationTest::canonical)
                    .allMatch(persistedResult::equals), "concurrent callers must observe one stored result");
            assertMatchState(fixture, completed);
            assertEquals(1, eventCount(fixture.tournamentId()));

            TournamentService restarted = newService(new DriverManagerDataSource(
                    DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
            assertEquals(canonical(completed), canonical(restarted.consumeBracketMatchResult(
                    fixture.tournamentId(), 2, fixture.match().id(), fixture.capabilityA())));
            assertMatchState(fixture, completed);
            assertEquals(1, eventCount(fixture.tournamentId()), "restart replay must not duplicate the audit event");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void resultAndStandingWritesRollbackWhenFinalAuditAppendFailsThenRetrySucceeds() {
        Fixture fixture = activeFinishedFixture("rollback-retry");
        AtomicBoolean failEventInsert = new AtomicBoolean(true);
        DataSource failingDataSource = failEventInsertOnce(dataSource, failEventInsert);
        JdbcTemplate failingJdbc = new JdbcTemplate(failingDataSource);
        TournamentRepository failingRepository = new MariaDbTournamentRepository(failingJdbc,
                new DataSourceTransactionManager(failingDataSource), JSON);
        GameRepository failingGames = new MariaDbGameRepository(failingJdbc, JSON,
                new DataSourceTransactionManager(failingDataSource));
        TournamentService failingService = new TournamentService(failingRepository, failingGames,
                new GameService(failingGames));

        assertThrows(DataAccessException.class, () -> failingService.consumeBracketMatchResult(
                fixture.tournamentId(), 2, fixture.match().id(), fixture.capabilityA()));
        assertFalse(failEventInsert.get(), "the JDBC failure injector must fire on the tournament_event INSERT");

        assertEquals(TournamentBracketMatch.Status.ACTIVE, loadMatch(fixture).status());
        assertEquals(TournamentRoundParticipant.Status.ACTIVE, loadStanding(fixture, fixture.match().participantARegistrationId()).status());
        assertEquals(TournamentRoundParticipant.Status.ACTIVE, loadStanding(fixture, fixture.match().participantBRegistrationId()).status());
        assertEquals(0, eventCount(fixture.tournamentId()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='BRACKET_MATCH_RESULT_CONSUMED'", Integer.class, fixture.tournamentId()));

        TournamentBracketMatch retried = failingService.consumeBracketMatchResult(fixture.tournamentId(), 2,
                fixture.match().id(), fixture.capabilityB());
        assertEquals(TournamentBracketMatch.Status.COMPLETED, retried.status());
        assertEquals(fixture.match().participantBRegistrationId(), retried.winnerRegistrationId());
        assertMatchState(fixture, retried);
        assertEquals(1, eventCount(fixture.tournamentId()));
    }

    @Test
    void fourEntrantTournamentRunsFromSemifinalsThroughPersistedFinalStandingsAfterServiceRestart() {
        TournamentViews.Created created = service.create("Four entrant end-to-end", 4, ApprovalMode.IMMEDIATE);
        java.util.Map<String, Entrant> entrantsById = new java.util.LinkedHashMap<>();
        for (int index = 1; index <= 4; index++) {
            String name = "Finalist " + index;
            String participantCapability = capability("four-entrant-final-" + index);
            String registrationId = service.apply(created.id(), name, participantCapability).registrationId();
            entrantsById.put(registrationId, new Entrant(registrationId, name, participantCapability));
        }
        Instant seededAt = Instant.now();
        repository.transact(created.id(), tx -> {
            tx.saveRound(new TournamentRound(created.id(), 1, TournamentRound.Type.RANDOM_LEAGUE,
                    TournamentRound.Status.CLOSED, 4, seededAt.plusSeconds(3600), seededAt, seededAt, 0));
            for (String registrationId : entrantsById.keySet())
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1, registrationId, 3,
                        TournamentRoundParticipant.Status.QUALIFIED, seededAt, 0));
            return null;
        });

        TournamentViews.BracketRoundCreated semifinals = service.createRoundTwoBracket(
                created.id(), created.organizerToken());
        assertEquals(TournamentRound.Type.SEMIFINAL, semifinals.round().type());
        assertEquals(2, semifinals.matches().size());
        java.util.Map<Integer, String> semifinalWinners = new java.util.LinkedHashMap<>();
        java.util.Map<Integer, String> semifinalLosers = new java.util.LinkedHashMap<>();
        for (TournamentBracketMatch match : semifinals.matches()) {
            assertEquals(TournamentBracketMatch.Status.SCHEDULED, match.status());
            String winner = match.participantARegistrationId();
            String loser = match.participantBRegistrationId();
            TournamentBracketMatch completed = finishAndConsumeBracketMatch(created, entrantsById, 2, match,
                    winner, "semifinal-" + match.matchOrder());
            assertEquals(winner, completed.winnerRegistrationId());
            assertEquals(loser, completed.loserRegistrationId());
            semifinalWinners.put(match.matchOrder(), winner);
            semifinalLosers.put(match.matchOrder(), loser);
            assertEquals(TournamentRoundParticipant.Status.ADVANCED,
                    loadStanding(new Fixture(created.id(), match, "", ""), winner).status());
            assertEquals(TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                    loadStanding(new Fixture(created.id(), match, "", ""), loser).status());
        }

        TournamentService.SemifinalFollowUps followUps = service.createSemifinalFollowUps(
                created.id(), 2, created.organizerToken());
        assertEquals(TournamentRound.Type.FINAL, followUps.finalRound().round().type());
        assertEquals(TournamentRound.Type.THIRD_PLACE, followUps.thirdPlaceRound().round().type());
        assertEquals(1, followUps.finalRound().matches().size());
        assertEquals(1, followUps.thirdPlaceRound().matches().size());
        TournamentBracketMatch finalMatch = followUps.finalRound().matches().get(0);
        TournamentBracketMatch thirdPlaceMatch = followUps.thirdPlaceRound().matches().get(0);
        assertEquals(java.util.Set.of(semifinalWinners.values().toArray(String[]::new)),
                java.util.Set.of(finalMatch.participantARegistrationId(), finalMatch.participantBRegistrationId()));
        assertEquals(java.util.Set.of(semifinalLosers.values().toArray(String[]::new)),
                java.util.Set.of(thirdPlaceMatch.participantARegistrationId(), thirdPlaceMatch.participantBRegistrationId()));

        String firstPlace = finalMatch.participantBRegistrationId();
        String secondPlace = finalMatch.participantARegistrationId();
        String thirdPlace = thirdPlaceMatch.participantBRegistrationId();
        String fourthPlace = thirdPlaceMatch.participantARegistrationId();
        TournamentBracketMatch thirdPlaceResult = finishAndConsumeBracketMatch(created, entrantsById, 4,
                thirdPlaceMatch, thirdPlace, "third-place");
        TournamentBracketMatch finalResult = finishAndConsumeBracketMatch(created, entrantsById, 3,
                finalMatch, firstPlace, "final");
        assertEquals(firstPlace, finalResult.winnerRegistrationId());
        assertEquals(secondPlace, finalResult.loserRegistrationId());
        assertEquals(thirdPlace, thirdPlaceResult.winnerRegistrationId());
        assertEquals(fourthPlace, thirdPlaceResult.loserRegistrationId());

        assertEquals(TournamentStatus.COMPLETED, service.publicTournament(created.id()).status());
        TournamentService restarted = newService(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
        assertEquals(TournamentStatus.COMPLETED, restarted.publicTournament(created.id()).status());
        TournamentViews.BracketSnapshot result = restarted.managerBracket(created.id(), created.organizerToken());
        java.util.Map<String, Integer> places = new java.util.HashMap<>();
        places.put(firstPlace, 1);
        places.put(secondPlace, 2);
        places.put(thirdPlace, 3);
        places.put(fourthPlace, 4);
        assertEquals(4, places.size());
        TournamentViews.BracketRoundSnapshot semifinalSnapshot = result.rounds().stream()
                .filter(round -> round.roundNo() == 2).findFirst().orElseThrow();
        assertEquals(TournamentRound.Type.SEMIFINAL, semifinalSnapshot.type());
        assertEquals(TournamentRound.Status.CLOSED, semifinalSnapshot.status());
        assertEquals(2, semifinalSnapshot.matches().size());
        assertEquals(new java.util.HashSet<>(semifinalWinners.values()),
                semifinalSnapshot.matches().stream().map(TournamentViews.BracketMatchSnapshot::winnerRegistrationId)
                        .collect(java.util.stream.Collectors.toSet()));
        assertEquals(new java.util.HashSet<>(semifinalLosers.values()),
                semifinalSnapshot.matches().stream().map(TournamentViews.BracketMatchSnapshot::loserRegistrationId)
                        .collect(java.util.stream.Collectors.toSet()));
        assertPlacementResult(result, 3, TournamentRound.Type.FINAL, firstPlace, secondPlace);
        assertPlacementResult(result, 4, TournamentRound.Type.THIRD_PLACE, thirdPlace, fourthPlace);
        assertEquals(4, result.finalStandings().size());
        assertEquals(1, result.finalStandings().stream().filter(row -> row.registrationId().equals(firstPlace))
                .findFirst().orElseThrow().finalRank());
        assertEquals(2, result.finalStandings().stream().filter(row -> row.registrationId().equals(secondPlace))
                .findFirst().orElseThrow().finalRank());
        assertEquals(3, result.finalStandings().stream().filter(row -> row.registrationId().equals(thirdPlace))
                .findFirst().orElseThrow().finalRank());
        assertEquals(4, result.finalStandings().stream().filter(row -> row.registrationId().equals(fourthPlace))
                .findFirst().orElseThrow().finalRank());
        assertTrue(result.finalStandings().stream().allMatch(row -> row.roundOneWins() == 3
                && row.eliminationRoundNo() == null && row.eliminationMatchId() == null));
        restarted.consumeBracketMatchResult(created.id(), 3, finalMatch.id(),
                entrantsById.get(firstPlace).capability());
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='BRACKET_MATCH_RESULT_CONSUMED'", Integer.class, created.id()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='TOURNAMENT_COMPLETED'", Integer.class, created.id()));
    }

    private TournamentBracketMatch finishAndConsumeBracketMatch(TournamentViews.Created tournament,
            java.util.Map<String, Entrant> entrantsById, int roundNo, TournamentBracketMatch scheduled,
            String winnerRegistrationId, String deviceSeed) {
        TournamentViews.BracketGameStarted started = service.createOrRecoverBracketGame(
                tournament.id(), roundNo, scheduled.id(), tournament.organizerToken());
        TournamentBracketMatch active = repository.transact(tournament.id(), tx ->
                tx.bracketMatch(roundNo, scheduled.id()).orElseThrow());
        assertEquals(TournamentBracketMatch.Status.ACTIVE, active.status());
        Entrant participantA = entrantsById.get(active.participantARegistrationId());
        Entrant participantB = entrantsById.get(active.participantBRegistrationId());
        String deviceA = UUID.nameUUIDFromBytes((deviceSeed + "-a").getBytes(StandardCharsets.UTF_8)).toString();
        String deviceB = UUID.nameUUIDFromBytes((deviceSeed + "-b").getBytes(StandardCharsets.UTF_8)).toString();
        var admittedA = service.joinBracketMatch(tournament.id(), roundNo, active.id(), participantA.capability(),
                deviceA);
        var admittedB = service.joinBracketMatch(tournament.id(), roundNo, active.id(), participantB.capability(),
                deviceB);
        assertEquals(started.publicGameId(), admittedA.id);
        assertEquals(started.publicGameId(), admittedB.id);
        assertEquals("T1", admittedA.deviceRoster.stream().filter(device -> deviceA.equals(device.deviceId))
                .findFirst().orElseThrow().teamId);
        assertEquals("T2", admittedB.deviceRoster.stream().filter(device -> deviceB.equals(device.deviceId))
                .findFirst().orElseThrow().teamId);

        jdbc.update("UPDATE game_match SET started_at=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 MINUTE) "
                + "WHERE public_id=?", active.publicGameId());
        games.mutateTournamentBracketGame(UUID.fromString(active.id()), active.publicGameId(), game -> {
            game.teams.stream().filter(team -> team.id.equals("T1")).findFirst().orElseThrow().rank =
                    active.participantARegistrationId().equals(winnerRegistrationId) ? 1 : 2;
            game.teams.stream().filter(team -> team.id.equals("T2")).findFirst().orElseThrow().rank =
                    active.participantBRegistrationId().equals(winnerRegistrationId) ? 1 : 2;
            game.status = "FINISHED";
            game.version++;
            return game;
        });
        assertEquals("FINISHED", games.findFinishedTournamentBracketGameSnapshot(UUID.fromString(active.id()),
                active.publicGameId()).game().status);
        return service.consumeBracketMatchResult(tournament.id(), roundNo, active.id(), participantA.capability());
    }

    private void assertPlacementResult(TournamentViews.BracketSnapshot snapshot, int roundNo,
            TournamentRound.Type type, String winnerId, String loserId) {
        TournamentViews.BracketRoundSnapshot round = snapshot.rounds().stream()
                .filter(candidate -> candidate.roundNo() == roundNo).findFirst().orElseThrow();
        assertEquals(type, round.type());
        assertEquals(TournamentRound.Status.CLOSED, round.status());
        assertEquals(1, round.matches().size());
        TournamentViews.BracketMatchSnapshot match = round.matches().get(0);
        assertEquals(TournamentBracketMatch.Status.COMPLETED, match.status());
        assertEquals(winnerId, match.winnerRegistrationId());
        assertEquals(loserId, match.loserRegistrationId());
        assertEquals(TournamentRoundParticipant.Status.ADVANCED, round.participants().stream()
                .filter(participant -> participant.registrationId().equals(winnerId)).findFirst().orElseThrow().state());
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH, round.participants().stream()
                .filter(participant -> participant.registrationId().equals(loserId)).findFirst().orElseThrow().state());
    }

    private Fixture activeFinishedFixture(String seed) {
        String capabilityA = capability(seed + "-a");
        String capabilityB = capability(seed + "-b");
        TournamentViews.Created created = service.create("Bracket result " + seed, 4, ApprovalMode.IMMEDIATE);
        String participantA = service.apply(created.id(), "Player A", capabilityA).registrationId();
        String participantB = service.apply(created.id(), "Player B", capabilityB).registrationId();
        service.closeRegistration(created.id(), created.organizerToken());
        service.startRoundOne(created.id(), 2, Instant.now().plusSeconds(3600), created.organizerToken());
        repository.transact(created.id(), tx -> {
            TournamentRound round = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                    TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(),
                    round.startedAt(), Instant.now(), round.version() + 1));
            for (String participantId : java.util.List.of(participantA, participantB)) {
                TournamentRoundParticipant row = tx.roundParticipant(1, participantId).orElseThrow();
                tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1, participantId, 3,
                        TournamentRoundParticipant.Status.QUALIFIED, row.createdAt(), row.version() + 1));
            }
            return null;
        });

        TournamentBracketMatch scheduled = service.createRoundTwoBracket(created.id(), created.organizerToken())
                .matches().stream().filter(row -> row.status() == TournamentBracketMatch.Status.SCHEDULED)
                .findFirst().orElseThrow();
        service.createOrRecoverBracketGame(created.id(), 2, scheduled.id(), created.organizerToken());
        TournamentBracketMatch active = repository.transact(created.id(), tx ->
                tx.bracketMatch(2, scheduled.id()).orElseThrow());
        GameState game = games.findById(active.publicGameId());
        String matchCapabilityA = active.participantARegistrationId().equals(participantA) ? capabilityA : capabilityB;
        String matchCapabilityB = active.participantBRegistrationId().equals(participantB) ? capabilityB : capabilityA;
        jdbc.update("UPDATE game_match SET started_at=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 MINUTE) WHERE public_id=?",
                active.publicGameId());
        game.teams.get(0).rank = 2;
        game.teams.get(1).rank = 1;
        game.status = "FINISHED";
        game.version++;
        games.save(game);
        assertEquals("FINISHED", jdbc.queryForObject("SELECT status FROM game_match WHERE public_id=?",
                String.class, active.publicGameId()));
        assertNotNull(jdbc.queryForObject("SELECT ended_at FROM game_match WHERE public_id=?", java.sql.Timestamp.class,
                active.publicGameId()));
        return new Fixture(created.id(), active, matchCapabilityA, matchCapabilityB);
    }

    private void assertMatchState(Fixture fixture, TournamentBracketMatch completed) {
        assertEquals(canonical(completed), loadMatch(fixture));
        assertEquals(TournamentRoundParticipant.Status.ADVANCED,
                loadStanding(fixture, completed.winnerRegistrationId()).status());
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                loadStanding(fixture, completed.loserRegistrationId()).status());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='BRACKET_MATCH_RESULT_CONSUMED'", Integer.class, fixture.tournamentId()));
    }

    private TournamentBracketMatch loadMatch(Fixture fixture) {
        return repository.transact(fixture.tournamentId(), tx ->
                tx.bracketMatch(2, fixture.match().id()).orElseThrow());
    }

    private TournamentRoundParticipant loadStanding(Fixture fixture, String participantId) {
        return repository.transact(fixture.tournamentId(), tx ->
                tx.roundParticipant(2, participantId).orElseThrow());
    }

    private int eventCount(String tournamentId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='BRACKET_MATCH_RESULT_CONSUMED'", Integer.class, tournamentId);
    }

    private static TournamentBracketMatch canonical(TournamentBracketMatch match) {
        Instant consumedAt = match.resultConsumedAt() == null ? null
                : match.resultConsumedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        return new TournamentBracketMatch(match.id(), match.tournamentId(), match.roundNo(), match.matchOrder(),
                match.participantARegistrationId(), match.participantBRegistrationId(), match.status(),
                match.winnerRegistrationId(), match.loserRegistrationId(), match.publicGameId(), match.gameId(),
                match.resultGameVersion(), match.resultGameEndedAt(), consumedAt, match.createdAt(), match.version());
    }

    private static TournamentService newService(DataSource source) {
        JdbcTemplate independentJdbc = new JdbcTemplate(source);
        TournamentRepository independentRepository = new MariaDbTournamentRepository(independentJdbc,
                new DataSourceTransactionManager(source), JSON);
        GameRepository independentGames = new MariaDbGameRepository(independentJdbc, JSON,
                new DataSourceTransactionManager(source));
        return new TournamentService(independentRepository, independentGames, new GameService(independentGames));
    }

    private static DataSource failEventInsertOnce(DataSource delegate, AtomicBoolean failNextInsert) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(delegate, args);
                        if ("getConnection".equals(method.getName()) && result instanceof Connection connection)
                            return wrapConnection(connection, failNextInsert);
                        return result;
                    } catch (InvocationTargetException invocationFailure) {
                        throw invocationFailure.getCause();
                    }
                });
    }

    private static Connection wrapConnection(Connection connection, AtomicBoolean failNextInsert) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(connection, args);
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0
                                && args[0] instanceof String sql && result instanceof PreparedStatement statement)
                            return wrapStatement(statement, sql, failNextInsert);
                        return result;
                    } catch (InvocationTargetException invocationFailure) {
                        throw invocationFailure.getCause();
                    }
                });
    }

    private static PreparedStatement wrapStatement(PreparedStatement statement, String sql,
            AtomicBoolean failNextInsert) {
        boolean isEventInsert = sql.stripLeading().toLowerCase(java.util.Locale.ROOT)
                .startsWith("insert into tournament_event");
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                    if (isEventInsert && "executeUpdate".equals(method.getName())
                            && failNextInsert.compareAndSet(true, false))
                        throw new SQLException("injected failure executing tournament_event INSERT");
                    try {
                        return method.invoke(statement, args);
                    } catch (InvocationTargetException invocationFailure) {
                        throw invocationFailure.getCause();
                    }
                });
    }

    private static String capability(String seed) {
        byte[] bytes;
        try {
            bytes = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record Fixture(String tournamentId, TournamentBracketMatch match,
            String capabilityA, String capabilityB) { }
    private record Entrant(String registrationId, String displayName, String capability) { }
}
