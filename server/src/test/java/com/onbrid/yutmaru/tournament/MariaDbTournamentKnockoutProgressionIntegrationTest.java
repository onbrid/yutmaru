package com.onbrid.yutmaru.tournament;

import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.api.GameService;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.MariaDbGameRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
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

/** Exercises persisted knockout progression against the same MariaDB/Testcontainers setup as production repositories. */
@Testcontainers
class MariaDbTournamentKnockoutProgressionIntegrationTest {
    private static final String IMAGE = "mariadb:10.11.16";
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    @Container private static final MariaDBContainer<?> DATABASE = new MariaDBContainer<>(IMAGE)
            .withDatabaseName("yutmaru_knockout_progression_test").withUsername("yutmaru_test")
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
    // Round-one three-win qualifiers are seeded directly; this test isolates persisted bracket progression.
    void fiveThroughEightQualifiersPersistAcrossKnockoutRoundsAndReachCorrectNextStage() {
        for (int qualifierCount = 5; qualifierCount <= 8; qualifierCount++) {
            TournamentViews.Created tournament = seedQualifiedEntrants(qualifierCount);
            TournamentService service = newService();

            Set<String> qualifiedIds = qualifiedRegistrationIds(tournament.id());
            TournamentViews.BracketRoundCreated round = service.createRoundTwoBracket(
                    tournament.id(), tournament.organizerToken());
            assertEquals(2, round.round().roundNo());
            assertEquals(TournamentRound.Type.KNOCKOUT, round.round().type());
            assertEquals(qualifiedIds, registrationIds(round.participants()));
            assertPersistedRound(service, tournament, round, qualifierCount, qualifiedIds);

            service = completeScheduledMatches(service, tournament, round);
            int previousRoundNo = round.round().roundNo();
            int expectedAdvancers = (qualifierCount + 1) / 2;
            assertEquals(expectedAdvancers, advancedCount(tournament.id(), previousRoundNo));

            // A newly constructed service/repository proves the next draw is recovered from MariaDB.
            service = newService();
            Set<String> persistedAdvancers = advancedRegistrationIds(tournament.id(), previousRoundNo);
            round = service.createNextBracketRound(tournament.id(), previousRoundNo, tournament.organizerToken());
            assertEquals(persistedAdvancers, registrationIds(round.participants()));
            int nextCount = expectedAdvancers;
            TournamentRound.Type expectedType = nextCount == 4 ? TournamentRound.Type.SEMIFINAL
                    : nextCount == 2 ? TournamentRound.Type.FINAL : TournamentRound.Type.KNOCKOUT;
            assertEquals(expectedType, round.round().type(), "qualifier count " + qualifierCount);
            assertPersistedRound(service, tournament, round, nextCount, persistedAdvancers);

            if (nextCount == 3) {
                service = completeScheduledMatches(service, tournament, round);
                service = newService();
                Set<String> finalAdvancers = advancedRegistrationIds(tournament.id(), round.round().roundNo());
                TournamentViews.BracketRoundCreated finalRound = service.createNextBracketRound(
                        tournament.id(), round.round().roundNo(), tournament.organizerToken());
                assertEquals(TournamentRound.Type.FINAL, finalRound.round().type());
                assertEquals(finalAdvancers, registrationIds(finalRound.participants()));
                assertPersistedRound(service, tournament, finalRound, 2, finalAdvancers);
                service = completeScheduledMatches(service, tournament, finalRound);
                TournamentViews.BracketSnapshot finalSnapshot = newService()
                        .managerBracket(tournament.id(), tournament.organizerToken());
                TournamentViews.BracketMatchSnapshot finalResult = roundSnapshot(finalSnapshot,
                        finalRound.round().roundNo()).matches().get(0);
                assertCompletedTournamentAndRanks(tournament, Map.of(
                        1, finalResult.winnerRegistrationId(), 2, finalResult.loserRegistrationId()));
            } else if (nextCount == 4) {
                int semifinalRoundNo = round.round().roundNo();
                service = completeScheduledMatches(service, tournament, round);
                TournamentViews.BracketSnapshot semifinalsSnapshot = service.managerBracket(
                        tournament.id(), tournament.organizerToken());
                TournamentViews.BracketRoundSnapshot semifinals = roundSnapshot(semifinalsSnapshot, semifinalRoundNo);
                Set<String> semifinalWinners = semifinals.matches().stream()
                        .map(TournamentViews.BracketMatchSnapshot::winnerRegistrationId).collect(Collectors.toSet());
                Set<String> semifinalLosers = semifinals.matches().stream()
                        .map(TournamentViews.BracketMatchSnapshot::loserRegistrationId).collect(Collectors.toSet());
                assertEquals(2, semifinalWinners.size());
                assertEquals(2, semifinalLosers.size());

                TournamentService.SemifinalFollowUps followUps = service.createSemifinalFollowUps(
                        tournament.id(), semifinalRoundNo, tournament.organizerToken());
                assertEquals(TournamentRound.Type.FINAL, followUps.finalRound().round().type());
                assertEquals(TournamentRound.Type.THIRD_PLACE, followUps.thirdPlaceRound().round().type());
                assertEquals(semifinalWinners, registrationIds(followUps.finalRound().participants()));
                assertEquals(semifinalLosers, registrationIds(followUps.thirdPlaceRound().participants()));
                assertEquals(semifinalWinners, matchSlots(followUps.finalRound().matches()));
                assertEquals(semifinalLosers, matchSlots(followUps.thirdPlaceRound().matches()));
                service = newService();
                assertPersistedRound(service, tournament, followUps.finalRound(), 2, semifinalWinners);
                assertPersistedRound(service, tournament, followUps.thirdPlaceRound(), 2, semifinalLosers);

                service = completeScheduledMatches(service, tournament, followUps.thirdPlaceRound());
                assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(tournament.id()).status());
                service = completeScheduledMatches(service, tournament, followUps.finalRound());
                TournamentViews.BracketSnapshot finalSnapshot = newService()
                        .managerBracket(tournament.id(), tournament.organizerToken());
                TournamentViews.BracketMatchSnapshot finalResult = roundSnapshot(finalSnapshot,
                        followUps.finalRound().round().roundNo()).matches().get(0);
                TournamentViews.BracketMatchSnapshot thirdPlaceResult = roundSnapshot(finalSnapshot,
                        followUps.thirdPlaceRound().round().roundNo()).matches().get(0);
                assertCompletedTournamentAndRanks(tournament, Map.of(
                        1, finalResult.winnerRegistrationId(), 2, finalResult.loserRegistrationId(),
                        3, thirdPlaceResult.winnerRegistrationId(), 4, thirdPlaceResult.loserRegistrationId()));
            }
        }
    }

    private TournamentViews.Created seedQualifiedEntrants(int count) {
        TournamentService service = newService();
        TournamentViews.Created tournament = service.create("MariaDB knockout " + count, count,
                ApprovalMode.IMMEDIATE);
        List<String> registrationIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String capability = capability(tournament.id() + "-entrant-" + i);
            TournamentViews.ApplicationReceipt applied = service.apply(tournament.id(), "Player " + i, capability);
            registrationIds.add(applied.registrationId());
        }
        service.startRoundOne(tournament.id(), count, Instant.now().plusSeconds(3600), tournament.organizerToken());

        TournamentRepository repository = newRepository(dataSource);
        Instant now = Instant.now();
        repository.transact(tournament.id(), tx -> {
            TournamentRound firstRound = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(firstRound.tournamentId(), firstRound.roundNo(), firstRound.type(),
                    TournamentRound.Status.CLOSED, firstRound.targetQualifiers(), firstRound.deadlineAt(),
                    firstRound.startedAt(), now, firstRound.version() + 1));
            for (String registrationId : registrationIds) {
                TournamentRoundParticipant participant = tx.roundParticipant(1, registrationId).orElseThrow();
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournament.id(), 1, registrationId, 3,
                        TournamentRoundParticipant.Status.QUALIFIED, participant.createdAt(), participant.version() + 1));
            }
            return null;
        });
        return tournament;
    }

    private void assertPersistedRound(TournamentService service, TournamentViews.Created tournament,
            TournamentViews.BracketRoundCreated created, int entrantCount, Set<String> expectedRegistrationIds) {
        TournamentViews.BracketSnapshot snapshot = service.managerBracket(tournament.id(), tournament.organizerToken());
        TournamentViews.BracketRoundSnapshot loaded = snapshot.rounds().stream()
                .filter(row -> row.roundNo() == created.round().roundNo()).findFirst().orElseThrow();
        for (TournamentViews.BracketRoundSnapshot previous : snapshot.rounds().stream()
                .filter(row -> row.roundNo() < created.round().roundNo()).toList()) {
            TournamentRound.Status expectedPreviousStatus = created.round().type() == TournamentRound.Type.THIRD_PLACE
                    && previous.type() == TournamentRound.Type.FINAL
                    ? TournamentRound.Status.ACTIVE : TournamentRound.Status.CLOSED;
            assertEquals(expectedPreviousStatus, previous.status());
        }
        assertEquals(created.round().type(), loaded.type());
        assertEquals(TournamentRound.Status.ACTIVE, loaded.status());
        assertEquals(entrantCount, loaded.participants().size());
        assertEquals(expectedRegistrationIds, loaded.participants().stream()
                .map(TournamentViews.BracketParticipantSnapshot::registrationId).collect(Collectors.toSet()));
        assertEquals(created.matches().size(), loaded.matches().size());
        assertEquals(created.matches().stream().map(TournamentBracketMatch::id).toList(),
                loaded.matches().stream().map(TournamentViews.BracketMatchSnapshot::matchId).toList());
        assertByeRowsAdvanceTheirStoredParticipant(loaded);
    }

    private void assertByeRowsAdvanceTheirStoredParticipant(TournamentViews.BracketRoundSnapshot round) {
        List<TournamentViews.BracketMatchSnapshot> byes = round.matches().stream()
                .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).toList();
        assertEquals(round.participants().size() % 2, byes.size());
        for (TournamentViews.BracketMatchSnapshot bye : byes) {
            boolean hasA = bye.participantARegistrationId() != null;
            boolean hasB = bye.participantBRegistrationId() != null;
            assertNotEquals(hasA, hasB, "a BYE must contain exactly one participant slot");
            String soleEntrant = hasA ? bye.participantARegistrationId() : bye.participantBRegistrationId();
            assertEquals(soleEntrant, bye.winnerRegistrationId());
            assertEquals(TournamentRoundParticipant.Status.ADVANCED, round.participants().stream()
                    .filter(participant -> participant.registrationId().equals(bye.winnerRegistrationId()))
                    .findFirst().orElseThrow().state());
        }
    }

    private TournamentService completeScheduledMatches(TournamentService initial,
            TournamentViews.Created tournament, TournamentViews.BracketRoundCreated round) {
        for (TournamentBracketMatch match : round.matches()) {
            if (match.status() != TournamentBracketMatch.Status.SCHEDULED) continue;
            TournamentService service = initial;
            TournamentViews.BracketGameStarted game = service.createOrRecoverBracketGame(
                    tournament.id(), round.round().roundNo(), match.id(), tournament.organizerToken());
            TournamentBracketMatch active = newRepository(dataSource).transact(tournament.id(), tx ->
                    tx.bracketMatch(round.round().roundNo(), match.id()).orElseThrow());
            String capabilityA = capabilityFor(tournament.id(), active.participantARegistrationId());
            String capabilityB = capabilityFor(tournament.id(), active.participantBRegistrationId());
            String deviceA = UUID.randomUUID().toString();
            String deviceB = UUID.randomUUID().toString();
            service.joinBracketMatch(tournament.id(), active.roundNo(), active.id(), capabilityA, deviceA);
            service.joinBracketMatch(tournament.id(), active.roundNo(), active.id(), capabilityB, deviceB);
            jdbc.update("UPDATE game_match SET started_at=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 MINUTE) WHERE public_id=?",
                    game.publicGameId());

            GameRepository games = new MariaDbGameRepository(jdbc, JSON,
                    new DataSourceTransactionManager(dataSource));
            games.mutateTournamentBracketGame(UUID.fromString(active.id()), active.publicGameId(), state -> {
                state.teams.stream().filter(team -> team.id.equals("T1")).findFirst().orElseThrow().rank = 1;
                state.teams.stream().filter(team -> team.id.equals("T2")).findFirst().orElseThrow().rank = 2;
                state.status = "FINISHED";
                state.version++;
                return state;
            });
            service.consumeBracketMatchResult(tournament.id(), active.roundNo(), active.id(), capabilityA);
            initial = newService();
        }
        return initial;
    }

    private int advancedCount(String tournamentId, int roundNo) {
        return newRepository(dataSource).transact(tournamentId, tx -> (int) tx.roundParticipants(roundNo).stream()
                .filter(participant -> participant.status() == TournamentRoundParticipant.Status.ADVANCED).count());
    }

    private Set<String> advancedRegistrationIds(String tournamentId, int roundNo) {
        return newRepository(dataSource).transact(tournamentId, tx -> tx.roundParticipants(roundNo).stream()
                .filter(participant -> participant.status() == TournamentRoundParticipant.Status.ADVANCED)
                .map(TournamentRoundParticipant::registrationId).collect(Collectors.toSet()));
    }

    private Set<String> qualifiedRegistrationIds(String tournamentId) {
        return newRepository(dataSource).transact(tournamentId, tx -> tx.roundParticipants(1).stream()
                .filter(participant -> participant.status() == TournamentRoundParticipant.Status.QUALIFIED)
                .map(TournamentRoundParticipant::registrationId).collect(Collectors.toSet()));
    }

    private static Set<String> registrationIds(List<TournamentRoundParticipant> participants) {
        return participants.stream().map(TournamentRoundParticipant::registrationId).collect(Collectors.toSet());
    }

    private static Set<String> matchSlots(List<TournamentBracketMatch> matches) {
        assertEquals(1, matches.size());
        TournamentBracketMatch match = matches.get(0);
        assertNotNull(match.participantARegistrationId());
        assertNotNull(match.participantBRegistrationId());
        return Set.of(match.participantARegistrationId(), match.participantBRegistrationId());
    }

    private void assertCompletedTournamentAndRanks(TournamentViews.Created tournament,
            Map<Integer, String> expectedRankToRegistration) {
        TournamentService restarted = newService();
        assertEquals(TournamentStatus.COMPLETED, restarted.publicTournament(tournament.id()).status());
        TournamentViews.BracketSnapshot snapshot = restarted.managerBracket(
                tournament.id(), tournament.organizerToken());
        Map<Integer, String> actualRankToRegistration = snapshot.finalStandings().stream()
                .filter(row -> row.finalRank() != null)
                .collect(Collectors.toMap(TournamentViews.FinalStandingSnapshot::finalRank,
                        TournamentViews.FinalStandingSnapshot::registrationId));
        assertEquals(expectedRankToRegistration, actualRankToRegistration);
        assertEquals(tournament.capacity(), snapshot.finalStandings().size());
        assertTrue(snapshot.finalStandings().stream().allMatch(row -> row.roundOneWins() == 3));
        assertTrue(snapshot.finalStandings().stream().filter(row -> row.finalRank() == null)
                .allMatch(row -> row.eliminationRoundNo() != null));
    }

    private static TournamentViews.BracketRoundSnapshot roundSnapshot(TournamentViews.BracketSnapshot snapshot,
            int roundNo) {
        return snapshot.rounds().stream().filter(round -> round.roundNo() == roundNo).findFirst().orElseThrow();
    }

    private TournamentService newService() {
        TournamentRepository repository = newRepository(dataSource);
        GameRepository games = new MariaDbGameRepository(jdbc, JSON, new DataSourceTransactionManager(dataSource));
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
        int index = participantNumber - 1;
        return capability(tournamentId + "-entrant-" + index);
    }

    private static String capability(String seed) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
