package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.api.GameService;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.MariaDbGameRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
class MariaDbTournamentRepositoryIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_tournament_test").withUsername("yutmaru_test")
            .withPassword("yutmaru_test").withUrlParam("sslMode", "disable");

    private static JdbcTemplate jdbc;
    private static TournamentRepository repository;
    private static TournamentService service;
    private static GameRepository games;

    @BeforeAll static void migrateAndCreateRepository() {
        Flyway.configure().dataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DataSource dataSource = new DriverManagerDataSource(DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        repository = new MariaDbTournamentRepository(jdbc, new DataSourceTransactionManager(dataSource), JSON);
        games = new MariaDbGameRepository(jdbc, JSON, new DataSourceTransactionManager(dataSource));
        service = new TournamentService(repository, games, new GameService(games));
    }

    @Test void createReadAndRulesJsonRoundTrip() {
        TournamentRules rules = new TournamentRules(3, true, BoardEngine.NoPiecesPolicy.SPEND_ONLY,
                BoardEngine.StartBackDoPolicy.FIRST_SQUARE, false);
        TournamentViews.Created created = service.create("Rules", 8, ApprovalMode.ORGANIZER, rules);

        Tournament persisted = repository.transact(created.id(), tx -> tx.tournament().orElseThrow());
        assertEquals(rules, persisted.rules());
        assertEquals(1, jdbc.queryForObject("SELECT game_rules_version FROM tournament WHERE id=?", Integer.class, created.id()));
        assertEquals("Rules", persisted.title());
        assertEquals(Integer.valueOf(1), repository.transact(created.id(), tx -> tx.tournamentEvents().size()));
    }

    @Test void fixedInstantRoundTripsThroughUtcDatetimeWithoutJvmTimezoneConversion() {
        String id = UUID.randomUUID().toString();
        Instant fixed = Instant.parse("2026-06-01T04:05:06.123456Z");
        Tournament tournament = new Tournament(id, "UTC", 2, ApprovalMode.ORGANIZER,
                TournamentStatus.RECRUITING, false, sha256("utc-manager"), fixed, 0, TournamentRules.defaults());

        repository.transact(id, tx -> { tx.saveTournament(tournament); return null; });

        assertEquals(fixed, repository.transact(id, tx -> tx.tournament().orElseThrow().createdAt()));
        assertEquals("2026-06-01 04:05:06.123456", jdbc.queryForObject(
                "SELECT DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s.%f') FROM tournament WHERE id=?", String.class, id));
    }

    @Test void completedTournamentStatusPersistsAndReloads() {
        String id = UUID.randomUUID().toString();
        Tournament completed = new Tournament(id, "Completed", 2, ApprovalMode.ORGANIZER,
                TournamentStatus.COMPLETED, false, sha256("completed-manager"), Instant.now(), 0,
                TournamentRules.defaults());

        repository.transact(id, tx -> { tx.saveTournament(completed); return null; });

        assertEquals(TournamentStatus.COMPLETED,
                repository.transact(id, tx -> tx.tournament().orElseThrow().status()));
        assertEquals("COMPLETED", jdbc.queryForObject(
                "SELECT status FROM tournament WHERE id=?", String.class, id));
    }

    @Test void roundOneZeroAndSingleQualifierFinalizationPersistsAtomicallyAndReplays() {
        for (int qualifiedCount : new int[] {0, 1}) {
            TournamentViews.Created created = service.create("Finalize " + qualifiedCount, 2,
                    ApprovalMode.IMMEDIATE);
            service.apply(created.id(), "P1", key(qualifiedCount * 2 + 1));
            service.apply(created.id(), "P2", key(qualifiedCount * 2 + 2));
            Instant now = Instant.now();
            service.startRoundOne(created.id(), 1, now.plusSeconds(3600), created.organizerToken());

            repository.transact(created.id(), tx -> {
                var participants = tx.roundParticipants(1);
                for (int i = 0; i < participants.size(); i++) {
                    var participant = participants.get(i);
                    boolean qualifies = i < qualifiedCount;
                    tx.saveRoundParticipant(new TournamentRoundParticipant(created.id(), 1,
                            participant.registrationId(), qualifies ? 3 : 0,
                            qualifies ? TournamentRoundParticipant.Status.QUALIFIED
                                    : TournamentRoundParticipant.Status.ELIMINATED,
                            participant.createdAt(), participant.version() + 1));
                }
                TournamentRound round = tx.round(1).orElseThrow();
                tx.saveRound(new TournamentRound(created.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                        round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(60), now,
                        round.version() + 1));
                return null;
            });

            TournamentViews.TournamentFinalized finalized = service.finalizeRoundOne(created.id(),
                    created.organizerToken());
            String expectedChampion = repository.transact(created.id(), tx -> tx.roundParticipants(1).stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.QUALIFIED)
                    .map(TournamentRoundParticipant::registrationId).findFirst().orElse(null));
            assertEquals(expectedChampion, finalized.championRegistrationId());
            assertEquals(TournamentStatus.COMPLETED,
                    repository.transact(created.id(), tx -> tx.tournament().orElseThrow().status()));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                    + "AND action='TOURNAMENT_COMPLETED'", Integer.class, created.id()));

            TournamentViews.TournamentFinalized replay = service.finalizeRoundOne(created.id(),
                    created.organizerToken());
            assertTrue(replay.replayed());
            assertEquals(finalized.championRegistrationId(), replay.championRegistrationId());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                    + "AND action='TOURNAMENT_COMPLETED'", Integer.class, created.id()));
        }
    }

    @Test void reapplicationFlushesReplacementBeforeSupersededPointerUpdate() {
        TournamentViews.Created created = service.create("Reapply", 5, ApprovalMode.ORGANIZER);
        String originalToken = key(1);
        var original = service.apply(created.id(), "한결", originalToken);
        service.reject(created.id(), original.registrationId(), created.organizerToken(), "이름 수정");

        String replacementToken = key(2);
        var replacement = service.reapply(created.id(), originalToken, "한결2", replacementToken);

        assertEquals(RegistrationStatus.SUPERSEDED, service.myRegistration(created.id(), originalToken).status());
        assertEquals(RegistrationStatus.PENDING, service.myRegistration(created.id(), replacementToken).status());
        assertEquals(replacement.registrationId(), jdbc.queryForObject(
                "SELECT superseded_by_registration_id FROM tournament_registration WHERE id=?", String.class, original.registrationId()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='REGISTRATION_REAPPLIED'", Integer.class, created.id()));
    }

    @Test void idempotencyCapabilityIsUniqueWithinTournament() throws Exception {
        TournamentViews.Created created = service.create("Dedup", 4, ApprovalMode.ORGANIZER);
        String capabilityHash = sha256(key(3));
        String registrationId = insertRegistration(created.id(), key(4));
        jdbc.update("INSERT INTO tournament_request_dedup "
                        + "(tournament_id,capability_hash,request_hash,registration_id,response_type,created_at) "
                        + "VALUES (?,?,?,?,?,CURRENT_TIMESTAMP(6))",
                created.id(), capabilityHash, sha256("request"), registrationId, "registration");
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO tournament_request_dedup "
                        + "(tournament_id,capability_hash,request_hash,registration_id,response_type,created_at) "
                        + "VALUES (?,?,?,?,?,CURRENT_TIMESTAMP(6))",
                created.id(), capabilityHash, sha256("request-2"), registrationId, "registration"));
    }

    @Test void failedAggregateWorkRollsBackTournamentAndAuditEvent() {
        String id = UUID.randomUUID().toString();
        Tournament tournament = new Tournament(id, "Rollback", 2, ApprovalMode.ORGANIZER,
                TournamentStatus.RECRUITING, false, sha256("manager"), Instant.now(), 0, TournamentRules.defaults());
        assertThrows(org.springframework.dao.DataAccessException.class, () -> repository.transact(id, tx -> {
            tx.saveTournament(tournament);
            tx.appendEvent(new TournamentEvent(UUID.randomUUID().toString(), id, Instant.now(), "X".repeat(70),
                    "ORGANIZER", "creator", "TOURNAMENT", id, null, "RECRUITING", "CREATED"));
            return null;
        }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament WHERE id=?", Integer.class, id));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=?", Integer.class, id));
    }

    @Test void concurrentApplicationsSerializeAtTournamentRowAndCannotOversubscribeLastSeat() throws Exception {
        TournamentViews.Created created = service.create("Capacity", 2, ApprovalMode.ORGANIZER);
        service.apply(created.id(), "첫 참가자", key(10));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<Boolean> first = pool.submit(() -> applyConcurrently(created.id(), "둘째", key(11), ready, start));
            java.util.concurrent.Future<Boolean> second = pool.submit(() -> applyConcurrently(created.id(), "셋째", key(12), ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            boolean firstSucceeded = first.get(20, TimeUnit.SECONDS);
            boolean secondSucceeded = second.get(20, TimeUnit.SECONDS);
            assertNotEquals(firstSucceeded, secondSucceeded, "exactly one request may claim the final seat");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_registration "
                + "WHERE tournament_id=? AND status IN ('PENDING','CONFIRMED')", Integer.class, created.id()));
    }

    @Test void concurrentRoundTwoBracketGenerationAcrossIndependentRepositoriesConverges() throws Exception {
        var created = service.create("Concurrent bracket", 4, ApprovalMode.IMMEDIATE);
        java.util.List<String> capabilities = java.util.stream.IntStream.range(0, 3)
                .mapToObj(i -> key(110 + i)).toList();
        java.util.List<String> participantIds = new java.util.ArrayList<>();
        for (int i = 0; i < capabilities.size(); i++)
            participantIds.add(service.apply(created.id(), "Qualifier " + i, capabilities.get(i)).registrationId());
        service.closeRegistration(created.id(), created.organizerToken());
        service.startRoundOne(created.id(), 3, Instant.now().plusSeconds(3600), created.organizerToken());

        Instant seededAt = Instant.now();
        repository.transact(created.id(), tx -> {
            TournamentRound roundOne = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(roundOne.tournamentId(), roundOne.roundNo(), roundOne.type(),
                    TournamentRound.Status.CLOSED, roundOne.targetQualifiers(), roundOne.deadlineAt(),
                    roundOne.startedAt(), seededAt, roundOne.version() + 1));
            for (String participantId : participantIds) {
                TournamentRoundParticipant participant = tx.roundParticipant(1, participantId).orElseThrow();
                tx.saveRoundParticipant(new TournamentRoundParticipant(participant.tournamentId(), 1,
                        participantId, 3, TournamentRoundParticipant.Status.QUALIFIED,
                        participant.createdAt(), participant.version() + 1));
            }
            return null;
        });

        // Separate DataSource, transaction manager, repository, and service instances model
        // requests handled by independent application workers against the same MariaDB.
        DataSource secondDataSource = new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
        TournamentRepository secondRepository = new MariaDbTournamentRepository(new JdbcTemplate(secondDataSource),
                new DataSourceTransactionManager(secondDataSource), JSON);
        TournamentService secondService = new TournamentService(secondRepository, games, new GameService(games));

        int invocations = 8;
        CountDownLatch ready = new CountDownLatch(invocations);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(invocations);
        java.util.List<java.util.concurrent.Future<TournamentViews.BracketRoundCreated>> calls = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < invocations; i++) {
                TournamentService caller = i % 2 == 0 ? service : secondService;
                calls.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("bracket race barrier timed out");
                    return caller.createRoundTwoBracket(created.id(), created.organizerToken());
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            java.util.List<TournamentViews.BracketRoundCreated> results = new java.util.ArrayList<>();
            for (var call : calls) results.add(call.get(30, TimeUnit.SECONDS));

            assertEquals(1, results.stream().filter(result -> !result.replayed()).count(),
                    "exactly one request creates the bracket; the rest replay persisted state");
            String expectedSignature = bracketSignature(results.get(0));
            assertTrue(results.stream().allMatch(result -> expectedSignature.equals(bracketSignature(result))),
                    "all independent workers must return the same persisted bracket");

            TournamentViews.BracketRoundCreated persisted = secondService.createRoundTwoBracket(
                    created.id(), created.organizerToken());
            assertTrue(persisted.replayed());
            assertEquals(expectedSignature, bracketSignature(persisted), "reloaded bracket must be stable");
            TournamentViews.BracketSnapshot recovered = secondService.managerBracket(created.id(), created.organizerToken());
            assertEquals(List.of(2), recovered.rounds().stream().map(TournamentViews.BracketRoundSnapshot::roundNo).toList(),
                    "snapshot GET must recover rounds using a new MariaDB repository instance");
            assertEquals(3, recovered.rounds().get(0).participants().size());
            assertTrue(recovered.rounds().get(0).matches().stream()
                    .anyMatch(match -> match.status() == TournamentBracketMatch.Status.BYE));
            assertEquals(3, persisted.participants().size());
            assertEquals(1, persisted.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).count());
            assertEquals(1, persisted.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED).count());

            java.util.List<String> matchedParticipants = persisted.matches().stream()
                    .flatMap(match -> java.util.stream.Stream.of(match.participantARegistrationId(),
                            match.participantBRegistrationId()))
                    .filter(java.util.Objects::nonNull).sorted().toList();
            assertEquals(participantIds.stream().sorted().toList(), matchedParticipants,
                    "each qualifier must occupy exactly one bracket slot");
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                    + "AND action='BRACKET_ROUND_CREATED'", Integer.class, created.id()),
                    "concurrent retries must append exactly one creation event");
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_round WHERE tournament_id=? AND round_no=2",
                    Integer.class, created.id()));
        } finally {
            pool.shutdownNow();
        }
    }

    private String bracketSignature(TournamentViews.BracketRoundCreated bracket) {
        String participants = bracket.participants().stream().map(TournamentRoundParticipant::registrationId)
                .sorted().collect(java.util.stream.Collectors.joining(","));
        String matches = bracket.matches().stream().map(match -> match.matchOrder() + ":" + match.status() + ":"
                        + match.participantARegistrationId() + ":" + match.participantBRegistrationId() + ":"
                        + match.winnerRegistrationId())
                .collect(java.util.stream.Collectors.joining("|"));
        return bracket.round().roundNo() + ":" + bracket.round().type() + ":" + participants + ":" + matches;
    }

    @Test void resultPersistsExactlyOnceAndRacesAcceptanceAgainstTargetClose() throws Exception {
        var created = service.create("Result race", 8, ApprovalMode.IMMEDIATE);
        java.util.List<String> caps = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> key(30 + i)).toList();
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < caps.size(); i++)
            ids.add(service.apply(created.id(), "P" + i, caps.get(i)).registrationId());
        service.startRoundOne(created.id(), 1, Instant.now().plusSeconds(3600), created.organizerToken());

        for (int i = 1; i <= 2; i++) {
            var challenge = service.createChallenge(created.id(), caps.get(0), ids.get(i));
            var active = service.acceptChallenge(created.id(), challenge.challengeId(), caps.get(i));
            finish(active.publicGameId(), 1, 2);
            service.consumeChallengeResult(created.id(), challenge.challengeId(), caps.get(0));
        }

        var acceptedBeforeClose = service.createChallenge(created.id(), caps.get(4), ids.get(5));
        var acceptedDrain = service.acceptChallenge(created.id(), acceptedBeforeClose.challengeId(), caps.get(5));

        var finalChallenge = service.createChallenge(created.id(), caps.get(0), ids.get(3));
        var finalActive = service.acceptChallenge(created.id(), finalChallenge.challengeId(), caps.get(3));
        finish(finalActive.publicGameId(), 1, 2);
        var pending = service.createChallenge(created.id(), caps.get(6), ids.get(7));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var consume = pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("race barrier timed out");
                return service.consumeChallengeResult(created.id(), finalChallenge.challengeId(), caps.get(0));
            });
            var accept = pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("race barrier timed out");
                try { return service.acceptChallenge(created.id(), pending.challengeId(), caps.get(7)); }
                catch (TournamentException rejectedByClose) {
                    if (rejectedByClose.code() != TournamentException.Code.INVALID_TRANSITION) throw rejectedByClose;
                    return null;
                }
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            TournamentMatchGame firstResult = consume.get(20, TimeUnit.SECONDS);
            var replay = service.consumeChallengeResult(created.id(), finalChallenge.challengeId(), caps.get(3));
            assertEquals(firstResult.challengeId(), replay.challengeId());
            assertEquals(firstResult.publicGameId(), replay.publicGameId());
            assertEquals(firstResult.winnerRegistrationId(), replay.winnerRegistrationId());
            assertEquals(firstResult.gameVersion(), replay.gameVersion());
            assertEquals(firstResult.consumedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS), replay.consumedAt());
            var acceptedChallenge = accept.get(20, TimeUnit.SECONDS);

            var finalState = repository.transact(created.id(), tx -> new Object[] {
                    tx.round(1).orElseThrow().status(), tx.challenge(finalChallenge.challengeId()).orElseThrow().status(),
                    tx.challenge(pending.challengeId()).orElseThrow().status(),
                    tx.roundParticipant(1, ids.get(0)).orElseThrow().wins() });
            assertEquals(TournamentRound.Status.CLOSING, finalState[0]);
            assertEquals(TournamentChallenge.Status.COMPLETED, finalState[1]);
            assertEquals(3, finalState[3]);
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_match_game WHERE challenge_id=?",
                    Integer.class, finalChallenge.challengeId()));

            finish(acceptedDrain.publicGameId(), 1, 2);
            var acceptedResult = service.consumeChallengeResult(created.id(), acceptedBeforeClose.challengeId(), caps.get(4));
            var acceptedReplay = service.consumeChallengeResult(created.id(), acceptedBeforeClose.challengeId(), caps.get(5));
            assertEquals(acceptedResult.winnerRegistrationId(), ids.get(4));
            assertEquals(acceptedResult.challengeId(), acceptedReplay.challengeId());
            assertEquals(acceptedResult.winnerRegistrationId(), acceptedReplay.winnerRegistrationId());
            assertEquals(acceptedResult.consumedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                    acceptedReplay.consumedAt());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_match_game WHERE challenge_id=?",
                    Integer.class, acceptedBeforeClose.challengeId()));
            var acceptedDrainState = repository.transact(created.id(), tx -> new Object[] {
                    tx.round(1).orElseThrow().status(), tx.challenge(acceptedBeforeClose.challengeId()).orElseThrow().status(),
                    tx.roundParticipant(1, ids.get(4)).orElseThrow().wins(),
                    tx.roundParticipant(1, ids.get(5)).orElseThrow().wins() });
            assertEquals(acceptedChallenge == null ? TournamentRound.Status.CLOSED : TournamentRound.Status.CLOSING,
                    acceptedDrainState[0]);
            assertEquals(TournamentChallenge.Status.COMPLETED, acceptedDrainState[1]);
            assertEquals(1, acceptedDrainState[2]);
            assertEquals(0, acceptedDrainState[3]);

            if (acceptedChallenge != null) {
                assertEquals(TournamentChallenge.Status.ACTIVE, acceptedChallenge.status());
                assertNotNull(acceptedChallenge.publicGameId());
                finish(acceptedChallenge.publicGameId(), 1, 2);
                var drained = service.consumeChallengeResult(created.id(), pending.challengeId(), caps.get(6));
                var drainedReplay = service.consumeChallengeResult(created.id(), pending.challengeId(), caps.get(7));
                assertEquals(drained.challengeId(), drainedReplay.challengeId());
                assertEquals(drained.winnerRegistrationId(), ids.get(6));
                assertEquals(drained.winnerRegistrationId(), drainedReplay.winnerRegistrationId());
                assertEquals(drained.consumedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                        drainedReplay.consumedAt());
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_match_game WHERE challenge_id=?",
                        Integer.class, pending.challengeId()));
                var drainedState = repository.transact(created.id(), tx -> new Object[] {
                        tx.round(1).orElseThrow().status(), tx.challenge(pending.challengeId()).orElseThrow().status(),
                        tx.roundParticipant(1, ids.get(6)).orElseThrow().wins(),
                        tx.roundParticipant(1, ids.get(7)).orElseThrow().wins() });
                assertEquals(TournamentRound.Status.CLOSED, drainedState[0]);
                assertEquals(TournamentChallenge.Status.COMPLETED, drainedState[1]);
                assertEquals(1, drainedState[2]);
                assertEquals(0, drainedState[3]);
            } else {
                assertEquals(TournamentChallenge.Status.CANCELLED_BY_ROUND_CLOSE, finalState[2]);
                var afterDrain = repository.transact(created.id(), tx -> new Object[] {
                        tx.round(1).orElseThrow().status(),
                        tx.roundParticipant(1, ids.get(4)).orElseThrow().status(),
                        tx.roundParticipant(1, ids.get(5)).orElseThrow().status() });
                assertEquals(TournamentRound.Status.CLOSED, afterDrain[0]);
                assertEquals(TournamentRoundParticipant.Status.ELIMINATED, afterDrain[1]);
                assertEquals(TournamentRoundParticipant.Status.ELIMINATED, afterDrain[2]);
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_match_game WHERE challenge_id=?",
                        Integer.class, pending.challengeId()));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void managerDeadlineCloseDrainsMultipleApprovedGamesAndKeepsAllThreeWinQualifiers() {
        var created = service.create("Deadline drain", 8, ApprovalMode.IMMEDIATE);
        List<String> capabilities = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> key(130 + i)).toList();
        List<String> participantIds = new java.util.ArrayList<>();
        for (int i = 0; i < capabilities.size(); i++)
            participantIds.add(service.apply(created.id(), "Player " + i, capabilities.get(i)).registrationId());
        Instant deadline = Instant.now().plusSeconds(3600);
        service.startRoundOne(created.id(), 1, deadline, created.organizerToken());

        // Give two participants two wins each. The final two approved matches are
        // disjoint so both remain active while the manager closes the expired round.
        for (int[] pairing : new int[][] {{0, 4}, {0, 5}, {2, 6}, {2, 7}}) {
            var challenge = service.createChallenge(created.id(), capabilities.get(pairing[0]),
                    participantIds.get(pairing[1]));
            var active = service.acceptChallenge(created.id(), challenge.challengeId(), capabilities.get(pairing[1]));
            finish(active.publicGameId(), 1, 2);
            var result = service.consumeChallengeResult(created.id(), challenge.challengeId(), capabilities.get(pairing[0]));
            assertEquals(participantIds.get(pairing[0]), result.winnerRegistrationId());
        }
        assertEquals(Integer.valueOf(2), repository.transact(created.id(), tx -> tx.roundParticipant(1, participantIds.get(0))
                .orElseThrow().wins()));
        assertEquals(Integer.valueOf(2), repository.transact(created.id(), tx -> tx.roundParticipant(1, participantIds.get(2))
                .orElseThrow().wins()));

        var firstChallenge = service.createChallenge(created.id(), capabilities.get(0), participantIds.get(1));
        var firstActive = service.acceptChallenge(created.id(), firstChallenge.challengeId(), capabilities.get(1));
        var secondChallenge = service.createChallenge(created.id(), capabilities.get(2), participantIds.get(3));
        var secondActive = service.acceptChallenge(created.id(), secondChallenge.challengeId(), capabilities.get(3));
        finish(firstActive.publicGameId(), 1, 2);
        finish(secondActive.publicGameId(), 1, 2);

        TournamentService deadlineService = new TournamentService(repository, games, new GameService(games),
                new java.security.SecureRandom(), java.time.Clock.fixed(deadline.plusSeconds(1), java.time.ZoneOffset.UTC));
        TournamentRound closing = deadlineService.closeRoundOne(created.id(), created.organizerToken());
        assertEquals(TournamentRound.Status.CLOSING, closing.status(),
                "deadline close must wait for both already-approved games");
        assertEquals(TournamentChallenge.Status.ACTIVE, repository.transact(created.id(), tx ->
                tx.challenge(firstChallenge.challengeId()).orElseThrow().status()));
        assertEquals(TournamentChallenge.Status.ACTIVE, repository.transact(created.id(), tx ->
                tx.challenge(secondChallenge.challengeId()).orElseThrow().status()));

        var firstResult = deadlineService.consumeChallengeResult(created.id(), firstChallenge.challengeId(), capabilities.get(0));
        assertEquals(participantIds.get(0), firstResult.winnerRegistrationId());
        var afterFirst = repository.transact(created.id(), tx -> new Object[] {
                tx.round(1).orElseThrow().status(),
                tx.roundParticipant(1, participantIds.get(0)).orElseThrow().wins(),
                tx.roundParticipant(1, participantIds.get(0)).orElseThrow().status(),
                tx.roundParticipant(1, participantIds.get(2)).orElseThrow().status() });
        assertEquals(TournamentRound.Status.CLOSING, afterFirst[0]);
        assertEquals(3, afterFirst[1]);
        assertEquals(TournamentRoundParticipant.Status.QUALIFIED, afterFirst[2]);
        assertEquals(TournamentRoundParticipant.Status.WAITING, afterFirst[3],
                "the other active result has not been consumed yet");

        var secondResult = deadlineService.consumeChallengeResult(created.id(), secondChallenge.challengeId(), capabilities.get(2));
        assertEquals(participantIds.get(2), secondResult.winnerRegistrationId());
        var drained = repository.transact(created.id(), tx -> new Object[] {
                tx.round(1).orElseThrow(),
                tx.roundParticipant(1, participantIds.get(0)).orElseThrow(),
                tx.roundParticipant(1, participantIds.get(2)).orElseThrow(),
                tx.roundParticipants(1).stream().filter(p -> p.status() == TournamentRoundParticipant.Status.QUALIFIED).count(),
                tx.roundParticipants(1).stream().filter(p -> p.status() == TournamentRoundParticipant.Status.ELIMINATED).count() });
        TournamentRound closed = (TournamentRound) drained[0];
        assertEquals(TournamentRound.Status.CLOSED, closed.status());
        assertNotNull(closed.endedAt());
        for (int index : new int[] {1, 2}) {
            TournamentRoundParticipant winner = (TournamentRoundParticipant) drained[index];
            assertEquals(3, winner.wins());
            assertEquals(TournamentRoundParticipant.Status.QUALIFIED, winner.status());
        }
        assertEquals(2L, drained[3], "both three-win participants advance even though the target was one");
        assertEquals(6L, drained[4], "all participants without three wins are eliminated after draining");
        assertEquals(TournamentChallenge.Status.COMPLETED, repository.transact(created.id(), tx ->
                tx.challenge(firstChallenge.challengeId()).orElseThrow().status()));
        assertEquals(TournamentChallenge.Status.COMPLETED, repository.transact(created.id(), tx ->
                tx.challenge(secondChallenge.challengeId()).orElseThrow().status()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='ROUND_CLOSED'", Integer.class, created.id()));
    }

    @Test void closingRoundFinalizationPersistsEliminationAndQualifiedStatusAtomically() {
        var created = service.create("Round finalization", 4, ApprovalMode.IMMEDIATE);
        String winnerCapability = key(80), loserCapability = key(81), waitingCapability = key(82);
        String winnerId = service.apply(created.id(), "Winner", winnerCapability).registrationId();
        String loserId = service.apply(created.id(), "Loser", loserCapability).registrationId();
        String waitingId = service.apply(created.id(), "Waiting", waitingCapability).registrationId();
        service.closeRegistration(created.id(), created.organizerToken());
        service.startRoundOne(created.id(), 2, Instant.now().plusSeconds(3600), created.organizerToken());
        var challenge = service.createChallenge(created.id(), winnerCapability, loserId);
        var active = service.acceptChallenge(created.id(), challenge.challengeId(), loserCapability);

        repository.transact(created.id(), tx -> {
            TournamentRound round = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                    TournamentRound.Status.CLOSING, round.targetQualifiers(), round.deadlineAt(),
                    round.startedAt(), null, round.version() + 1));
            return null;
        });
        finish(active.publicGameId(), 1, 2);
        service.consumeChallengeResult(created.id(), challenge.challengeId(), winnerCapability);

        TournamentRound closed = repository.transact(created.id(), tx -> tx.round(1).orElseThrow());
        assertEquals(TournamentRound.Status.CLOSED, closed.status());
        assertNotNull(closed.endedAt());
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(created.id(), tx ->
                tx.roundParticipant(1, winnerId).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(created.id(), tx ->
                tx.roundParticipant(1, loserId).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(created.id(), tx ->
                tx.roundParticipant(1, waitingId).orElseThrow().status()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tournament_event WHERE tournament_id=? "
                + "AND action='ROUND_CLOSED'", Integer.class, created.id()));
    }

    private void finish(String publicGameId, int t1Rank, int t2Rank) {
        GameState game = games.findById(publicGameId);
        long gameId = games.findTournamentGameIdentityByPublicId(publicGameId).persistedGameId();
        jdbc.update("UPDATE game_match SET started_at=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 MINUTE) WHERE id=?",
                gameId);
        game.status = "FINISHED";
        game.teams.get(0).rank = t1Rank;
        game.teams.get(1).rank = t2Rank;
        games.save(game);
    }

    private boolean applyConcurrently(String tournamentId, String name, String key,
                                      CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start barrier timed out");
        try { service.apply(tournamentId, name, key); return true; }
        catch (TournamentException error) {
            if (error.code() == TournamentException.Code.TOURNAMENT_FULL) return false;
            throw error;
        }
    }

    private String insertRegistration(String tournamentId, String token) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tournament_registration (id,tournament_id,participant_number,display_name,"
                        + "participant_token_hash,status,applied_at) VALUES (?,?,?,?,?,'PENDING',CURRENT_TIMESTAMP(6))",
                id, tournamentId, 1, "테스트", sha256(token));
        return id;
    }

    private static String key(int seed) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) seed);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
