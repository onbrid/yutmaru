package com.onbrid.yutmaru.tournament;

import static com.onbrid.yutmaru.tournament.TournamentException.Code.*;
import static com.onbrid.yutmaru.tournament.TournamentViews.*;
import static org.junit.jupiter.api.Assertions.*;

import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.storage.InMemoryGameRepository;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TournamentServiceTest {
    private InMemoryTournamentRepository repository;
    private InMemoryGameRepository games;
    private TournamentService service;

    @BeforeEach
    void setUp() {
        repository = new InMemoryTournamentRepository();
        games = new InMemoryGameRepository();
        service = new TournamentService(repository, games, new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void concurrentApplicationsCannotOverbookFinalSeat() throws Exception {
        var event = create(4, ApprovalMode.IMMEDIATE);
        int attempts = 24;
        var ready = new CountDownLatch(attempts);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(attempts);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                int n = i;
                calls.add(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        service.apply(event.id(), "Player " + n, key("request-" + n));
                        return true;
                    } catch (TournamentException e) {
                        assertEquals(TOURNAMENT_FULL, e.code());
                        return false;
                    }
                });
            }
            var futures = calls.stream().map(pool::submit).toList();
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            int accepted = 0;
            for (var future : futures) if (future.get(5, TimeUnit.SECONDS)) accepted++;
            assertEquals(4, accepted);
            assertEquals(4, service.publicTournament(event.id()).confirmedCount());
            assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(event.id()).status());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void participantAndManagerBracketSnapshotsReadAllPersistedKnockoutRoundsWithoutGameIds() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        var entries = java.util.stream.IntStream.range(0, 4)
                .mapToObj(i -> service.apply(event.id(), "Player " + i, key("snapshot-" + i))).toList();
        Instant now = Instant.parse("2026-12-03T03:00:00Z");
        repository.transact(event.id(), tx -> {
            for (int roundNo = 2; roundNo <= 5; roundNo++) {
                TournamentRound.Type type = roundNo == 2 ? TournamentRound.Type.SEMIFINAL
                        : roundNo == 3 ? TournamentRound.Type.FINAL
                        : roundNo == 4 ? TournamentRound.Type.THIRD_PLACE : TournamentRound.Type.KNOCKOUT;
                tx.saveRound(new TournamentRound(event.id(), roundNo, type,
                        roundNo == 2 || roundNo == 5 ? TournamentRound.Status.ACTIVE : TournamentRound.Status.PLANNED,
                        2, null, now, null, 0));
                for (int i = 0; i < (roundNo == 5 ? 3 : 4); i++) {
                    var registration = entries.get(i);
                    tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), roundNo,
                            registration.registrationId(), 0,
                            roundNo == 2 || roundNo == 5 ? TournamentRoundParticipant.Status.ACTIVE
                                    : TournamentRoundParticipant.Status.WAITING, now, 0));
                }
            }
            tx.saveBracketMatch(new TournamentBracketMatch("semi-a", event.id(), 2, 1,
                    entries.get(0).registrationId(), entries.get(1).registrationId(),
                    TournamentBracketMatch.Status.ACTIVE, null, null, "public-game-active", 100L,
                    null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("semi-b", event.id(), 2, 2,
                    entries.get(2).registrationId(), entries.get(3).registrationId(),
                    TournamentBracketMatch.Status.COMPLETED, entries.get(2).registrationId(),
                    entries.get(3).registrationId(), "public-game-done", 101L, 1L, now, now,
                    now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("final", event.id(), 3, 1,
                    entries.get(0).registrationId(), entries.get(2).registrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null,
                    null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("third", event.id(), 4, 1,
                    entries.get(1).registrationId(), entries.get(3).registrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null,
                    null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("bye", event.id(), 5, 1,
                    entries.get(0).registrationId(), null, TournamentBracketMatch.Status.BYE,
                    entries.get(0).registrationId(), null, null, null, null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch("bye-round-game", event.id(), 5, 2,
                    entries.get(1).registrationId(), entries.get(2).registrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null,
                    null, null, null, now, 0));
            return null;
        });

        var participantSnapshot = service.participantBracket(event.id(), entries.get(0).participantToken());
        var managerSnapshot = service.managerBracket(event.id(), event.organizerToken());
        assertEquals(List.of(2, 3, 4, 5), participantSnapshot.rounds().stream()
                .map(BracketRoundSnapshot::roundNo).toList());
        assertEquals(participantSnapshot, managerSnapshot);
        assertEquals(TournamentRound.Type.SEMIFINAL, participantSnapshot.rounds().get(0).type());
        assertEquals(TournamentRound.Type.FINAL, participantSnapshot.rounds().get(1).type());
        assertEquals(TournamentRound.Type.THIRD_PLACE, participantSnapshot.rounds().get(2).type());
        assertEquals(TournamentBracketMatch.Status.BYE, participantSnapshot.rounds().get(3).matches().get(0).status());
        assertNull(participantSnapshot.rounds().get(3).matches().get(0).publicGameId());
        assertEquals("public-game-active", participantSnapshot.rounds().get(0).matches().get(0).publicGameId());
        assertEquals(TournamentBracketMatch.Status.COMPLETED,
                participantSnapshot.rounds().get(0).matches().get(1).status());
        assertFalse(hasComponent(BracketMatchSnapshot.class, "gameId"));
        assertCode(FORBIDDEN, () -> service.participantBracket(event.id(), "invalid-capability"));
        assertCode(NOT_FOUND, () -> service.participantBracket("missing-tournament", entries.get(0).participantToken()));
        assertCode(FORBIDDEN, () -> service.managerBracket(event.id(), "wrong-manager"));

        TournamentRepository missingIdentityRepository = new TournamentRepository() {
            @Override public <T> T transact(String tournamentId,
                    java.util.function.Function<Transaction, T> work) {
                return repository.transact(tournamentId, tx -> {
                    Transaction filtered = (Transaction) Proxy.newProxyInstance(Transaction.class.getClassLoader(),
                            new Class<?>[] { Transaction.class }, (proxy, method, args) -> {
                                if (method.getName().equals("registrations"))
                                    return tx.registrations().stream().filter(registration ->
                                            !registration.id().equals(entries.get(3).registrationId())).toList();
                                try {
                                    return method.invoke(tx, args);
                                } catch (InvocationTargetException cause) {
                                    throw cause.getCause();
                                }
                            });
                    return work.apply(filtered);
                });
            }
        };
        TournamentService corruptService = new TournamentService(missingIdentityRepository, games);
        assertCode(INVALID_TRANSITION, () -> corruptService.participantBracket(event.id(), entries.get(0).participantToken()));
    }

    @Test
    void legacyCreateSnapshotsCurrentFrontendRuleDefaultsAndStateChangesPreserveThem() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        Tournament tournament = repository.transact(event.id(), TournamentRepository.Transaction::tournament).orElseThrow();
        assertEquals(TournamentRules.defaults(), tournament.rules());
        assertEquals(4, tournament.rules().piecesPerTeam());
        assertFalse(tournament.rules().backDoEnabled());
        assertEquals(BoardEngine.NoPiecesPolicy.PLACE_FIRST, tournament.rules().noPiecesPolicy());
        assertEquals(BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, tournament.rules().startBackDoPolicy());
        assertTrue(tournament.rules().determineTeamOrder());
        assertEquals(tournament.rules(), tournament.withState(TournamentStatus.REGISTRATION_CLOSED, true).rules());
    }

    @Test
    void createStoresExplicitImmutableRuleSnapshot() {
        var rules = new TournamentRules(2, true, BoardEngine.NoPiecesPolicy.SPEND_ONLY,
                BoardEngine.StartBackDoPolicy.FIRST_SQUARE, false);
        var event = service.create("Custom tournament", 8, ApprovalMode.ORGANIZER, rules);
        Tournament tournament = repository.transact(event.id(), TournamentRepository.Transaction::tournament).orElseThrow();
        assertEquals(rules, tournament.rules());
        assertEquals(rules, service.publicTournament(event.id()).rules());
    }

    @Test
    void tournamentRulesRejectNullPoliciesAndPieceCountsOutsideGameRange() {
        assertThrows(IllegalArgumentException.class, () -> new TournamentRules(1, false,
                BoardEngine.NoPiecesPolicy.PLACE_FIRST, BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, true));
        assertThrows(IllegalArgumentException.class, () -> new TournamentRules(5, false,
                BoardEngine.NoPiecesPolicy.PLACE_FIRST, BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, true));
        assertThrows(IllegalArgumentException.class, () -> new TournamentRules(4, false,
                null, BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, true));
        assertThrows(IllegalArgumentException.class, () -> new TournamentRules(4, false,
                BoardEngine.NoPiecesPolicy.PLACE_FIRST, null, true));
    }

    @Test
    void createRejectsNullRuleSnapshot() {
        assertCode(INVALID_REQUEST, () -> service.create("Tournament", 8, ApprovalMode.IMMEDIATE, null));
    }

    @Test
    void tournamentCapacityAllowsTwoAndRejectsOne() {
        var two = service.create("Two-person tournament", 2, ApprovalMode.IMMEDIATE);
        assertEquals(2, repository.transact(two.id(), TournamentRepository.Transaction::tournament)
                .orElseThrow().capacity());
        assertCode(INVALID_REQUEST, () -> service.create("One-person tournament", 1, ApprovalMode.IMMEDIATE));
        assertThrows(IllegalArgumentException.class, () -> new Tournament("invalid", "One", 1,
                ApprovalMode.IMMEDIATE, TournamentStatus.RECRUITING, false, "hash", Instant.now(), 0,
                TournamentRules.defaults()));
    }

    @Test
    void pendingApplicationReservesSeatAndRejectionReopensAutoClosedRecruitment() {
        var event = create(4, ApprovalMode.ORGANIZER);
        List<ApplicationReceipt> receipts = new ArrayList<>();
        for (int i = 0; i < 4; i++) receipts.add(service.apply(event.id(), "Applicant " + i, key("apply-" + i)));
        assertEquals(4, service.publicTournament(event.id()).pendingCount());
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(event.id()).status());
        assertFalse(service.publicTournament(event.id()).manuallyClosed());
        assertCode(TOURNAMENT_FULL, () -> service.apply(event.id(), "Late", key("late")));
        service.reject(event.id(), receipts.get(0).registrationId(), event.organizerToken(), "Not eligible");
        assertEquals(TournamentStatus.RECRUITING, service.publicTournament(event.id()).status());
        assertEquals(RegistrationStatus.PENDING, service.apply(event.id(), "Replacement", key("replacement")).status());
        List<TournamentEvent> events = repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents);
        assertTrue(events.stream().anyMatch(e -> e.action().equals("REGISTRATION_AUTO_CLOSED")
                && e.reason().equals("CAPACITY_REACHED")));
        assertTrue(events.stream().anyMatch(e -> e.action().equals("REGISTRATION_REJECTED")
                && e.stateBefore().equals(RegistrationStatus.PENDING.name())
                && e.stateAfter().equals(RegistrationStatus.REJECTED.name())
                && e.reason().equals("Not eligible")));
        assertTrue(events.stream().anyMatch(e -> e.action().equals("REGISTRATION_REOPENED")
                && e.stateBefore().equals(TournamentStatus.REGISTRATION_CLOSED.name())
                && e.stateAfter().equals(TournamentStatus.RECRUITING.name())));
    }

    @Test
    void idempotencyKeyReplaysSafeReceiptAndRejectsDifferentPayload() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        String key = key("same-idempotency-key");
        var first = service.apply(event.id(), "Min Su", key);
        var retry = service.apply(event.id(), "Min Su", key);
        assertEquals(first.registrationId(), retry.registrationId());
        assertEquals(first.participantNumber(), retry.participantNumber());
        assertTrue(retry.replayed());
        assertEquals(key, retry.participantToken());
        assertEquals(1, service.publicTournament(event.id()).confirmedCount());
        assertCode(IDEMPOTENCY_KEY_REUSED, () -> service.apply(event.id(), "Changed Name", key));
    }

    @Test
    void sameNameIsAllowedAndParticipantNumberDisambiguates() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        var first = service.apply(event.id(), "  Min   Su ", key("duplicate-name-1"));
        var second = service.apply(event.id(), "Min Su", key("duplicate-name-2"));
        assertEquals(1, first.participantNumber());
        assertEquals(2, second.participantNumber());
        assertNotEquals(first.registrationId(), second.registrationId());
        assertEquals("Min Su", service.organizerRegistrations(event.id(), event.organizerToken()).get(0).displayName());
        assertCode(INVALID_REQUEST, () -> service.apply(event.id(), "\u0000", key("invalid-name")));
    }

    @Test
    void manualClosedAndFullRecruitmentReturnDifferentErrors() {
        var full = create(4, ApprovalMode.IMMEDIATE);
        for (int i = 0; i < 4; i++) service.apply(full.id(), "F" + i, key("full-" + i));
        assertCode(TOURNAMENT_FULL, () -> service.apply(full.id(), "Fifth", key("full-5")));
        assertFalse(service.publicTournament(full.id()).manuallyClosed());
        var manuallyClosed = create(4, ApprovalMode.IMMEDIATE);
        service.closeRegistration(manuallyClosed.id(), manuallyClosed.organizerToken());
        assertTrue(service.publicTournament(manuallyClosed.id()).manuallyClosed());
        assertCode(REGISTRATION_CLOSED, () -> service.apply(manuallyClosed.id(), "Applicant", key("closed")));
    }

    @Test
    void organizerRemovalReleasesAutoClosedSeatAndAuditsActorAndReason() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        List<ApplicationReceipt> applicants = new ArrayList<>();
        for (int i = 0; i < 4; i++) applicants.add(service.apply(event.id(), "Player " + i, key("remove-auto-" + i)));
        assertFalse(service.publicTournament(event.id()).manuallyClosed());

        var removed = service.removeRegistration(event.id(), applicants.get(1).registrationId(),
                event.organizerToken(), "  Duplicate entry  ");

        assertEquals(RegistrationStatus.WITHDRAWN, removed.status());
        assertNull(removed.rejectionReason());
        assertEquals(TournamentStatus.RECRUITING, service.publicTournament(event.id()).status());
        assertEquals(3, service.publicTournament(event.id()).confirmedCount());
        TournamentEvent audit = repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents)
                .stream().filter(e -> e.action().equals("REGISTRATION_REMOVED_BY_ORGANIZER")).findFirst().orElseThrow();
        assertEquals("ORGANIZER", audit.actorType());
        assertEquals("organizer", audit.actorId());
        assertEquals(applicants.get(1).registrationId(), audit.entityId());
        assertEquals(RegistrationStatus.CONFIRMED.name(), audit.stateBefore());
        assertEquals(RegistrationStatus.WITHDRAWN.name(), audit.stateAfter());
        assertEquals("Duplicate entry", audit.reason());
    }

    @Test
    void organizerCanRemovePendingRegistrationButCannotRemoveInactiveOrWithInvalidReason() {
        var event = create(4, ApprovalMode.ORGANIZER);
        var applicant = service.apply(event.id(), "Pending player", key("remove-pending"));
        assertCode(FORBIDDEN, () -> service.removeRegistration(event.id(), applicant.registrationId(),
                "wrong-organizer-token", "Reason"));
        assertCode(INVALID_REQUEST, () -> service.removeRegistration(event.id(), applicant.registrationId(),
                event.organizerToken(), "  "));
        assertCode(INVALID_REQUEST, () -> service.removeRegistration(event.id(), applicant.registrationId(),
                event.organizerToken(), "x".repeat(201)));

        assertEquals(RegistrationStatus.WITHDRAWN, service.removeRegistration(event.id(), applicant.registrationId(),
                event.organizerToken(), "Eligibility").status());
        assertCode(INVALID_TRANSITION, () -> service.removeRegistration(event.id(), applicant.registrationId(),
                event.organizerToken(), "Second removal"));
        assertEquals(TournamentStatus.RECRUITING, service.publicTournament(event.id()).status());

        var unicodeEvent = create(4, ApprovalMode.ORGANIZER);
        var unicodeApplicant = service.apply(unicodeEvent.id(), "Unicode", key("unicode-reason"));
        assertEquals(RegistrationStatus.WITHDRAWN, service.removeRegistration(unicodeEvent.id(),
                unicodeApplicant.registrationId(), unicodeEvent.organizerToken(), "🙂".repeat(200)).status());
    }

    @Test
    void manualReopenRequiresManualClosureAndAvailableSeat() {
        var event = create(4, ApprovalMode.ORGANIZER);
        service.closeRegistration(event.id(), event.organizerToken());
        assertCode(FORBIDDEN, () -> service.reopenRegistration(event.id(), "wrong-token"));
        var reopened = service.reopenRegistration(event.id(), event.organizerToken());
        assertEquals(TournamentStatus.RECRUITING, reopened.status());
        assertFalse(reopened.manuallyClosed());
        assertCode(INVALID_TRANSITION, () -> service.reopenRegistration(event.id(), event.organizerToken()));
        assertTrue(repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents).stream()
                .anyMatch(e -> e.action().equals("REGISTRATION_REOPENED") && e.reason().equals("MANUAL_REOPEN")));

        var full = create(2, ApprovalMode.IMMEDIATE);
        service.apply(full.id(), "Full one", key("reopen-full-1"));
        service.apply(full.id(), "Full two", key("reopen-full-2"));
        repository.transact(full.id(), tx -> {
            Tournament tournament = tx.tournament().orElseThrow();
            tx.saveTournament(tournament.withState(TournamentStatus.REGISTRATION_CLOSED, true));
            return null;
        });
        assertCode(TOURNAMENT_FULL, () -> service.reopenRegistration(full.id(), full.organizerToken()));
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(full.id()).status());
        assertTrue(service.publicTournament(full.id()).manuallyClosed());
    }

    @Test
    void organizerRemovalKeepsManualClosureAndCanBeFollowedByManualReopen() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        var applicant = service.apply(event.id(), "Player", key("remove-manual"));
        service.closeRegistration(event.id(), event.organizerToken());

        service.removeRegistration(event.id(), applicant.registrationId(), event.organizerToken(), "Organizer request");
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(event.id()).status());
        assertTrue(service.publicTournament(event.id()).manuallyClosed());
        assertEquals(TournamentStatus.RECRUITING,
                service.reopenRegistration(event.id(), event.organizerToken()).status());
    }

    @Test
    void cancellationWorksOnlyBeforeBracketLockAndStoresReasonInAudit() {
        var recruiting = create(4, ApprovalMode.IMMEDIATE);
        var applicant = service.apply(recruiting.id(), "Player before cancel", key("cancel-player"));
        assertCode(FORBIDDEN, () -> service.cancel(recruiting.id(), "wrong-token", "Cancelled by host"));
        assertCode(INVALID_REQUEST, () -> service.cancel(recruiting.id(), recruiting.organizerToken(), null));
        assertCode(INVALID_REQUEST, () -> service.cancel(recruiting.id(), recruiting.organizerToken(), "x".repeat(201)));

        var cancelled = service.cancel(recruiting.id(), recruiting.organizerToken(), "  Venue unavailable  ");
        assertEquals(TournamentStatus.CANCELLED, cancelled.status());
        assertFalse(cancelled.manuallyClosed());
        assertCode(INVALID_TRANSITION,
                () -> service.cancel(recruiting.id(), recruiting.organizerToken(), "Cancel again"));
        assertCode(TOURNAMENT_CANCELLED,
                () -> service.apply(recruiting.id(), "Late applicant", key("after-cancel")));
        assertCode(INVALID_TRANSITION,
                () -> service.approve(recruiting.id(), applicant.registrationId(), recruiting.organizerToken()));
        assertCode(INVALID_TRANSITION,
                () -> service.reject(recruiting.id(), applicant.registrationId(), recruiting.organizerToken(), "Rejected"));
        assertCode(INVALID_TRANSITION,
                () -> service.removeRegistration(recruiting.id(), applicant.registrationId(),
                        recruiting.organizerToken(), "Removed"));
        assertCode(INVALID_TRANSITION,
                () -> service.withdraw(recruiting.id(), applicant.participantToken()));
        TournamentEvent cancellation = repository.transact(recruiting.id(),
                TournamentRepository.Transaction::tournamentEvents).stream()
                .filter(e -> e.action().equals("TOURNAMENT_CANCELLED")).findFirst().orElseThrow();
        assertEquals("ORGANIZER", cancellation.actorType());
        assertEquals("organizer", cancellation.actorId());
        assertEquals(TournamentStatus.RECRUITING.name(), cancellation.stateBefore());
        assertEquals(TournamentStatus.CANCELLED.name(), cancellation.stateAfter());
        assertEquals("Venue unavailable", cancellation.reason());

        var manuallyClosed = create(4, ApprovalMode.IMMEDIATE);
        service.closeRegistration(manuallyClosed.id(), manuallyClosed.organizerToken());
        assertEquals(TournamentStatus.CANCELLED, service.cancel(manuallyClosed.id(),
                manuallyClosed.organizerToken(), "Host cancelled event").status());
    }

    @Test
    void staleFullInvariantIsCommittedBeforeFullErrorIsReturned() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        repository.transact(event.id(), tx -> {
            for (int i = 1; i <= 4; i++) tx.saveRegistration(new TournamentRegistration("reg-" + i, event.id(), i,
                    "Player " + i, "token-hash-" + i, RegistrationStatus.CONFIRMED,
                    Instant.parse("2026-12-03T03:00:00Z"), null, null));
            return null;
        });
        assertCode(TOURNAMENT_FULL, () -> service.apply(event.id(), "Late", key("late-invariant")));
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(event.id()).status());
    }

    @Test
    void organizerAndParticipantAuthorizationAndTransitionsAreEnforced() {
        var event = create(4, ApprovalMode.ORGANIZER);
        var receipt = service.apply(event.id(), "Applicant", key("permission"));
        assertCode(FORBIDDEN, () -> service.approve(event.id(), receipt.registrationId(), "wrong-secret"));
        assertCode(FORBIDDEN, () -> service.myRegistration(event.id(), "wrong-participant-secret"));
        var approved = service.approve(event.id(), receipt.registrationId(), event.organizerToken());
        assertEquals(RegistrationStatus.CONFIRMED, approved.status());
        var retry = service.apply(event.id(), "Applicant", receipt.participantToken());
        assertTrue(retry.replayed());
        assertEquals(RegistrationStatus.CONFIRMED, retry.status());
        assertEquals(receipt.participantToken(), retry.participantToken());
        assertCode(INVALID_TRANSITION, () -> service.approve(event.id(), receipt.registrationId(), event.organizerToken()));
        assertEquals(RegistrationStatus.WITHDRAWN, service.withdraw(event.id(), receipt.participantToken()).status());
        assertCode(INVALID_TRANSITION, () -> service.withdraw(event.id(), receipt.participantToken()));
    }

    @Test
    void rejectedApplicantCanExplicitlyReapplyWithoutDuplicatingParticipant() {
        var event = create(4, ApprovalMode.ORGANIZER);
        var receipt = service.apply(event.id(), "Applicant", key("reapply-original"));
        service.reject(event.id(), receipt.registrationId(), event.organizerToken(), "Retry later");
        var resubmitted = service.reapply(event.id(), receipt.participantToken(), " Applicant  Again ", key("reapply-new"));
        assertNotEquals(receipt.registrationId(), resubmitted.registrationId());
        assertEquals(2, resubmitted.participantNumber());
        assertEquals(receipt.registrationId(), service.myRegistration(event.id(), receipt.participantToken()).id());
        TournamentRegistration superseded = repository.transact(event.id(),
                tx -> tx.registrationById(receipt.registrationId()).orElseThrow());
        assertEquals(RegistrationStatus.SUPERSEDED, superseded.status());
        assertEquals(resubmitted.registrationId(), superseded.supersededByRegistrationId());
        assertEquals(RegistrationStatus.PENDING, resubmitted.status());
        assertEquals(1, service.publicTournament(event.id()).pendingCount());
        assertCode(INVALID_TRANSITION,
                () -> service.reapply(event.id(), receipt.participantToken(), "Another", key("old-source-new-key")));
        var retry = service.reapply(event.id(), receipt.participantToken(), "Applicant Again", key("reapply-new"));
        assertEquals(resubmitted.registrationId(), retry.registrationId());
        assertTrue(retry.replayed());
        assertEquals(key("reapply-new"), retry.participantToken());
    }

    @Test
    void finalSeatReapplyReplayWorksAfterAutoCloseAndSupersedesSourceAtomically() {
        var event = create(4, ApprovalMode.ORGANIZER);
        var source = service.apply(event.id(), "Source", key("source-key"));
        service.withdraw(event.id(), source.participantToken());
        for (int i = 0; i < 3; i++) service.apply(event.id(), "Other " + i, key("other-" + i));

        String reapplyKey = key("final-seat-reapply");
        var first = service.reapply(event.id(), source.participantToken(), "Source again", reapplyKey);
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(event.id()).status());
        assertEquals(4, service.publicTournament(event.id()).pendingCount());
        var retry = service.reapply(event.id(), source.participantToken(), "Source again", reapplyKey);
        assertTrue(retry.replayed());
        assertEquals(first.registrationId(), retry.registrationId());
        assertEquals(RegistrationStatus.PENDING, retry.status());
        assertEquals(reapplyKey, retry.participantToken());
        assertCode(INVALID_TRANSITION,
                () -> service.reapply(event.id(), source.participantToken(), "Source third", key("source-extra-seat")));
        assertEquals(4, service.publicTournament(event.id()).pendingCount());
    }

    @Test
    void newestReapplicationCanReapplyAgainAfterItIsRejected() {
        var event = create(5, ApprovalMode.ORGANIZER);
        var original = service.apply(event.id(), "Player", key("chain-original"));
        service.reject(event.id(), original.registrationId(), event.organizerToken(), "Try again");
        var second = service.reapply(event.id(), original.participantToken(), "Player two", key("chain-second"));
        service.reject(event.id(), second.registrationId(), event.organizerToken(), "One more time");
        var third = service.reapply(event.id(), second.participantToken(), "Player three", key("chain-third"));
        assertNotEquals(original.registrationId(), second.registrationId());
        assertNotEquals(second.registrationId(), third.registrationId());
        assertEquals(RegistrationStatus.SUPERSEDED, service.myRegistration(event.id(), second.participantToken()).status());
        assertEquals(RegistrationStatus.PENDING, third.status());
        assertEquals(1, service.publicTournament(event.id()).pendingCount());
    }

    @Test
    void cancelledTournamentHasItsOwnApplicationError() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        repository.transact(event.id(), tx -> {
            tx.saveTournament(tx.tournament().orElseThrow().withState(TournamentStatus.CANCELLED, true));
            return null;
        });
        assertCode(TOURNAMENT_CANCELLED, () -> service.apply(event.id(), "Applicant", key("cancel")));
    }

    @Test
    void hashesPersistAndPublicResponsesExposeNoSecrets() {
        var event = create(4, ApprovalMode.ORGANIZER);
        String key = key("secret-idempotency");
        var receipt = service.apply(event.id(), "Applicant", key);
        Tournament stored = repository.transact(event.id(), tx -> tx.tournament().orElseThrow());
        TournamentRegistration storedRegistration = repository.transact(event.id(),
                tx -> tx.registrationById(receipt.registrationId()).orElseThrow());
        TournamentIdempotency storedIdempotency = repository.transact(event.id(),
                tx -> tx.idempotencyByKeyHash(hashForTest(key)).orElseThrow());
        assertNotEquals(event.organizerToken(), stored.organizerTokenHash());
        assertNotEquals(receipt.participantToken(), storedRegistration.participantTokenHash());
        assertNotEquals(key, storedIdempotency.keyHash());
        assertFalse(hasComponent(PublicTournament.class, "organizerTokenHash"));
        assertFalse(hasComponent(PublicRegistration.class, "participantTokenHash"));
        assertFalse(hasComponent(PublicTournament.class, "managerCapability"));
        assertFalse(hasComponent(PublicTournament.class, "participantToken"));
        assertFalse(hasComponent(PublicTournament.class, "organizerTokenHash"));
        assertFalse(hasComponent(PublicTournament.class, "participantTokenHash"));
        assertEquals(1, service.organizerRegistrations(event.id(), event.organizerToken()).size());
    }

    @Test
    void namesValidateNullBlankAndUnicodeCodePointBoundaries() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        assertCode(INVALID_REQUEST, () -> service.apply(event.id(), null, key("null-name")));
        assertCode(INVALID_REQUEST, () -> service.apply(event.id(), " \t\n ", key("blank-name")));
        var exactlyTwenty = service.apply(event.id(), "🙂".repeat(20), key("twenty-codepoints"));
        assertEquals(1, exactlyTwenty.participantNumber());
        assertCode(INVALID_REQUEST, () -> service.apply(event.id(), "🙂".repeat(21), key("twenty-one-codepoints")));
    }

    @Test
    void recruitmentStateChangesAppendAuditableEventsInOrder() {
        var event = create(4, ApprovalMode.ORGANIZER);
        var applicant = service.apply(event.id(), "Applicant", key("audit-application"));
        service.closeRegistration(event.id(), event.organizerToken());
        List<TournamentEvent> audit = repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents);
        assertEquals("TOURNAMENT_CREATED", audit.get(0).action());
        assertNull(audit.get(0).stateBefore());
        assertEquals(TournamentStatus.RECRUITING.name(), audit.get(0).stateAfter());
        TournamentEvent application = audit.stream().filter(e -> e.action().equals("REGISTRATION_APPLIED")).findFirst().orElseThrow();
        assertEquals("PARTICIPANT", application.actorType());
        assertNull(application.stateBefore());
        assertEquals(RegistrationStatus.PENDING.name(), application.stateAfter());
        assertEquals("NEW_APPLICATION", application.reason());
        assertTrue(audit.stream().anyMatch(e -> e.action().equals("REGISTRATION_MANUALLY_CLOSED")
                && e.stateBefore().equals(TournamentStatus.RECRUITING.name())
                && e.stateAfter().equals(TournamentStatus.REGISTRATION_CLOSED.name())
                && e.reason().equals("MANUAL_CLOSE")));
        assertTrue(audit.stream().allMatch(e -> e.occurredAt().equals(Instant.parse("2026-12-03T03:00:00Z"))));
        assertNotNull(applicant.registrationId());
    }

    @Test
    void failedTransactionDoesNotPersistPartialChanges() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        List<TournamentEvent> before = repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents);
        assertThrows(IllegalStateException.class, () -> repository.transact(event.id(), tx -> {
            tx.saveTournament(tx.tournament().orElseThrow().withState(TournamentStatus.REGISTRATION_CLOSED, true));
            tx.appendEvent(new TournamentEvent("rollback-event", event.id(), Instant.now(), "ROLLBACK",
                    "SYSTEM", "test", "TOURNAMENT", event.id(), TournamentStatus.RECRUITING.name(),
                    TournamentStatus.REGISTRATION_CLOSED.name(), "TEST"));
            throw new IllegalStateException("rollback");
        }));
        assertEquals(TournamentStatus.RECRUITING, service.publicTournament(event.id()).status());
        assertEquals(before, repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents));
    }

    @Test
    void roundOneStartRequiresManagerClosedRecruitmentAndValidTargetAndDeadline() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        var first = service.apply(event.id(), "First", key("round-first"));
        var second = service.apply(event.id(), "Second", key("round-second"));
        Instant deadline = Instant.parse("2026-12-03T04:00:00Z");
        assertCode(FORBIDDEN, () -> service.startRoundOne(event.id(), 1, deadline, "wrong"));
        assertCode(INVALID_TRANSITION, () -> service.startRoundOne(event.id(), 1, deadline, event.organizerToken()));
        service.closeRegistration(event.id(), event.organizerToken());
        assertCode(INVALID_REQUEST, () -> service.startRoundOne(event.id(), 0, deadline, event.organizerToken()));
        assertCode(INVALID_REQUEST, () -> service.startRoundOne(event.id(), 3, deadline, event.organizerToken()));
        assertCode(INVALID_REQUEST, () -> service.startRoundOne(event.id(), 1,
                Instant.parse("2026-12-03T03:00:00Z"), event.organizerToken()));
        RoundStarted started = service.startRoundOne(event.id(), 1, deadline, event.organizerToken());
        assertEquals(TournamentRound.Type.RANDOM_LEAGUE, started.round().type());
        assertEquals(TournamentRound.Status.ACTIVE, started.round().status());
        assertEquals(2, started.participantCount());
        int participantCount = repository.transact(event.id(), tx -> Integer.valueOf(tx.roundParticipants(1).size()));
        int totalWins = repository.transact(event.id(), tx -> Integer.valueOf(tx.roundParticipants(1).stream()
                .mapToInt(TournamentRoundParticipant::wins).sum()));
        assertEquals(2, participantCount);
        assertEquals(0, totalWins);
        assertCode(INVALID_TRANSITION, () -> service.startRoundOne(event.id(), 1, deadline, event.organizerToken()));
        assertNotNull(first.registrationId());
        assertNotNull(second.registrationId());
    }

    @Test
    void roundStartRequiresAtLeastTwoConfirmedParticipants() {
        var event = create(4, ApprovalMode.ORGANIZER);
        String token = key("pending-only");
        service.apply(event.id(), "Applicant", token);
        service.closeRegistration(event.id(), event.organizerToken());
        assertCode(INVALID_TRANSITION, () -> service.startRoundOne(event.id(), 1,
                Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken()));
    }

    @Test
    void roundOneStartRejectsClosedRecruitmentWhileAnyApplicationIsPendingWithoutWrites() {
        var event = create(4, ApprovalMode.ORGANIZER);
        var approved = service.apply(event.id(), "Approved", key("round-pending-approved"));
        var pending = service.apply(event.id(), "Pending", key("round-pending-unresolved"));
        service.approve(event.id(), approved.registrationId(), event.organizerToken());
        service.closeRegistration(event.id(), event.organizerToken());

        List<TournamentEvent> eventsBefore = repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents);
        int participantCountBefore = repository.transact(event.id(), tx -> Integer.valueOf(tx.roundParticipants(1).size()));

        assertEquals(RegistrationStatus.PENDING, pending.status());
        assertEquals(RegistrationStatus.CONFIRMED, service.organizerRegistrations(event.id(), event.organizerToken())
                .stream().filter(r -> r.id().equals(approved.registrationId())).findFirst().orElseThrow().status());
        assertCode(INVALID_TRANSITION, () -> service.startRoundOne(event.id(), 1,
                Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken()));

        boolean roundCreated = repository.transact(event.id(), tx -> Boolean.valueOf(tx.round(1).isPresent()));
        int participantCountAfter = repository.transact(event.id(), tx -> tx.roundParticipants(1).size());
        assertFalse(roundCreated);
        assertEquals(participantCountBefore, participantCountAfter);
        assertEquals(eventsBefore, repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents));
    }

    @Test
    void roundTwoBracketGenerationHandlesTwoThreeAndFourQualifiersAndReplaysStoredDraw() {
        for (int count = 2; count <= 4; count++) {
            var event = closedRoundWithQualifiers("bracket-size-" + count, count, count);
            BracketRoundCreated created = service.createRoundTwoBracket(event.id(), event.organizerToken());
            assertFalse(created.replayed());
            assertEquals(count, created.participants().size());
            assertEquals(count, created.matches().stream().mapToInt(match ->
                    (match.participantARegistrationId() == null ? 0 : 1)
                            + (match.participantBRegistrationId() == null ? 0 : 1)).sum());
            assertEquals(count == 2 ? TournamentRound.Type.FINAL
                            : count == 3 ? TournamentRound.Type.KNOCKOUT : TournamentRound.Type.SEMIFINAL,
                    created.round().type());
            assertEquals(count == 2 ? 1 : 2, created.round().targetQualifiers());
            assertEquals(count == 3 ? 1 : count / 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED).count());
            assertEquals(count == 3 ? 1 : 0, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).count());
            List<String> expected = registrations(event.id());
            List<String> paired = created.matches().stream()
                    .flatMap(match -> java.util.stream.Stream.of(match.participantARegistrationId(),
                            match.participantBRegistrationId()))
                    .filter(Objects::nonNull).sorted().toList();
            assertEquals(expected.stream().sorted().toList(), paired);
            BracketRoundCreated replay = service.createRoundTwoBracket(event.id(), event.organizerToken());
            assertTrue(replay.replayed());
            assertEquals(created.round(), replay.round());
            assertEquals(created.participants(), replay.participants());
            assertEquals(created.matches(), replay.matches());
            long bracketEventCount = repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                    .filter(e -> e.action().equals("BRACKET_ROUND_CREATED")).count());
            assertEquals(1L, bracketEventCount);
        }
    }

    @Test
    void roundTwoBracketGenerationPairsFiveToEightQualifiersWithSingleByeOnlyWhenOdd() {
        for (int count = 5; count <= 8; count++) {
            var event = closedRoundWithQualifiers("bracket-large-size-" + count, count, count);
            BracketRoundCreated created = service.createRoundTwoBracket(event.id(), event.organizerToken());

            assertFalse(created.replayed());
            assertEquals(TournamentRound.Type.KNOCKOUT, created.round().type());
            assertEquals((count + 1) / 2, created.round().targetQualifiers());
            assertEquals(count / 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED).count());
            assertEquals(count % 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).count());

            List<String> expected = registrations(event.id()).stream().sorted().toList();
            List<String> slotted = created.matches().stream()
                    .flatMap(match -> java.util.stream.Stream.of(match.participantARegistrationId(),
                            match.participantBRegistrationId()))
                    .filter(Objects::nonNull).sorted().toList();
            assertEquals(expected, slotted, "every qualified registration must occur in exactly one bracket slot");

            BracketRoundCreated replay = service.createRoundTwoBracket(event.id(), event.organizerToken());
            assertTrue(replay.replayed());
            assertEquals(created.round(), replay.round());
            assertEquals(created.participants(), replay.participants());
            assertEquals(created.matches(), replay.matches());
            long bracketEventCount = repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                    .filter(e -> e.action().equals("BRACKET_ROUND_CREATED")).count());
            assertEquals(1L, bracketEventCount);
        }
    }

    @Test
    void nextBracketRoundDrawsOnlyAdvancedEntrantsAndClosesPreviousRound() {
        for (int advancedCount : List.of(2, 3, 4, 5)) {
            int firstBracketEntrants = advancedCount == 2 ? 4 : advancedCount * 2;
            if (advancedCount == 3) firstBracketEntrants = 5;
            var event = completedBracketRound("next-round-" + advancedCount, firstBracketEntrants);
            BracketRoundCreated created = service.createNextBracketRound(event.id(), 2, event.organizerToken());

            assertFalse(created.replayed());
            assertEquals(3, created.round().roundNo());
            assertEquals(advancedCount, created.participants().size());
            assertEquals(advancedCount == 2 ? TournamentRound.Type.FINAL
                            : advancedCount == 4 ? TournamentRound.Type.SEMIFINAL : TournamentRound.Type.KNOCKOUT,
                    created.round().type());
            assertEquals((advancedCount + 1) / 2, created.round().targetQualifiers());
            assertEquals(advancedCount % 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).count());
            assertEquals(advancedCount / 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED).count());
            assertTrue(created.participants().stream().allMatch(p ->
                    p.status() == TournamentRoundParticipant.Status.ACTIVE
                            || p.status() == TournamentRoundParticipant.Status.ADVANCED));
            assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx ->
                    tx.round(2).orElseThrow()).status());
            BracketRoundCreated replay = service.createNextBracketRound(event.id(), 2, event.organizerToken());
            assertTrue(replay.replayed());
            assertEquals(created.round(), replay.round());
            assertEquals(created.participants(), replay.participants());
            assertEquals(created.matches(), replay.matches());
        }
    }

    @Test
    void nextBracketRoundQualifierCountsHandleNineAndCapacityBoundary() {
        for (int entrantCount : List.of(9, 127, 128)) {
            var event = completedBracketRound("next-round-edge-" + entrantCount, entrantCount);
            BracketRoundCreated created = service.createNextBracketRound(
                    event.id(), 2, event.organizerToken());

            int expectedAdvancers = (entrantCount + 1) / 2;
            assertEquals(entrantCount == 9 ? 5 : 64, expectedAdvancers);
            assertEquals(expectedAdvancers, created.participants().size());
            List<TournamentRoundParticipant> persistedParticipants = repository.transact(event.id(), tx ->
                    tx.roundParticipants(3));
            assertEquals(expectedAdvancers, persistedParticipants.size());
            assertEquals((expectedAdvancers + 1) / 2, created.round().targetQualifiers());
            assertEquals(created.round(), repository.transact(event.id(), tx -> tx.round(3).orElseThrow()));

            assertEquals(expectedAdvancers / 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED).count());
            assertEquals(expectedAdvancers % 2, created.matches().stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).count());
            long priorRoundByeCount = repository.transact(event.id(), tx -> tx.bracketMatches(2).stream()
                    .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).count());
            assertEquals((long) (entrantCount % 2), priorRoundByeCount);

            List<String> expectedAdvancerIds = repository.transact(event.id(), tx -> tx.roundParticipants(2).stream()
                    .filter(participant -> participant.status() == TournamentRoundParticipant.Status.ADVANCED)
                    .map(TournamentRoundParticipant::registrationId).sorted().toList());
            List<String> slottedParticipantIds = created.matches().stream()
                    .flatMap(match -> java.util.stream.Stream.of(match.participantARegistrationId(),
                            match.participantBRegistrationId()))
                    .filter(Objects::nonNull).sorted().toList();
            assertEquals(expectedAdvancers, expectedAdvancerIds.size());
            assertEquals(expectedAdvancerIds, persistedParticipants.stream()
                    .map(TournamentRoundParticipant::registrationId).sorted().toList());
            assertEquals(expectedAdvancerIds, slottedParticipantIds,
                    "every prior-round advancer must occupy exactly one match slot");
            assertEquals(expectedAdvancers, slottedParticipantIds.stream().distinct().count());
        }
    }

    @Test
    void nextBracketRoundReplayRejectsCorruptedTypeParticipantsAndSeats() {
        var wrongType = completedBracketRound("next-replay-corrupt-type", 8);
        service.createNextBracketRound(wrongType.id(), 2, wrongType.organizerToken());
        repository.transact(wrongType.id(), tx -> {
            TournamentRound round = tx.round(3).orElseThrow();
            tx.saveRound(new TournamentRound(wrongType.id(), 3, TournamentRound.Type.FINAL,
                    round.status(), round.targetQualifiers(), round.deadlineAt(), round.startedAt(),
                    round.endedAt(), round.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(
                wrongType.id(), 2, wrongType.organizerToken()));

        var wrongParticipants = completedBracketRound("next-replay-corrupt-participants", 8);
        service.createNextBracketRound(wrongParticipants.id(), 2, wrongParticipants.organizerToken());
        repository.transact(wrongParticipants.id(), tx -> {
            TournamentRoundParticipant participant = tx.roundParticipants(3).get(0);
            tx.saveRoundParticipant(new TournamentRoundParticipant(wrongParticipants.id(), 3,
                    participant.registrationId(), participant.wins(), TournamentRoundParticipant.Status.ELIMINATED,
                    participant.createdAt(), participant.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(
                wrongParticipants.id(), 2, wrongParticipants.organizerToken()));

        var wrongSeats = completedBracketRound("next-replay-corrupt-seats", 8);
        service.createNextBracketRound(wrongSeats.id(), 2, wrongSeats.organizerToken());
        TournamentService corruptedSeatView = serviceWithMatchReadOverride(wrongSeats.id(), 3, matches -> {
            TournamentBracketMatch first = matches.get(0);
            TournamentBracketMatch second = matches.get(1);
            TournamentBracketMatch duplicateSeat = new TournamentBracketMatch(second.id(), second.tournamentId(),
                    second.roundNo(), second.matchOrder(), first.participantARegistrationId(),
                    second.participantBRegistrationId(), second.status(), null, null, null, null, null,
                    null, null, second.createdAt(), second.version());
            return List.of(first, duplicateSeat);
        });
        assertCode(INVALID_TRANSITION, () -> corruptedSeatView.createNextBracketRound(
                wrongSeats.id(), 2, wrongSeats.organizerToken()));
    }

    @Test
    void nextBracketRoundReplayRejectsClosedRoundWithUnfinishedMatches() {
        var scheduledRound = completedBracketRound("next-replay-closed-scheduled", 8);
        service.createNextBracketRound(scheduledRound.id(), 2, scheduledRound.organizerToken());
        repository.transact(scheduledRound.id(), tx -> {
            TournamentRound round = tx.round(3).orElseThrow();
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                    TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(),
                    round.startedAt(), round.endedAt(), round.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(
                scheduledRound.id(), 2, scheduledRound.organizerToken()));

        var activeRound = completedBracketRound("next-replay-closed-active", 8);
        BracketRoundCreated active = service.createNextBracketRound(
                activeRound.id(), 2, activeRound.organizerToken());
        TournamentBracketMatch scheduledMatch = active.matches().stream()
                .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED)
                .findFirst().orElseThrow();
        service.createOrRecoverBracketGame(activeRound.id(), 3, scheduledMatch.id(), activeRound.organizerToken());
        repository.transact(activeRound.id(), tx -> {
            TournamentRound round = tx.round(3).orElseThrow();
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                    TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(),
                    round.startedAt(), round.endedAt(), round.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(
                activeRound.id(), 2, activeRound.organizerToken()));
    }

    @Test
    void nextBracketRoundReplayRejectsUnfinishedMatchParticipantWithoutActiveStanding() {
        var event = completedBracketRound("next-replay-unfinished-nonactive-standing", 8);
        service.createNextBracketRound(event.id(), 2, event.organizerToken());
        repository.transact(event.id(), tx -> {
            TournamentBracketMatch match = tx.bracketMatches(3).stream()
                    .filter(candidate -> candidate.status() == TournamentBracketMatch.Status.SCHEDULED)
                    .findFirst().orElseThrow();
            TournamentRoundParticipant participant = tx.roundParticipant(3,
                    match.participantARegistrationId()).orElseThrow();
            tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), 3,
                    participant.registrationId(), participant.wins(), TournamentRoundParticipant.Status.ADVANCED,
                    participant.createdAt(), participant.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(
                event.id(), 2, event.organizerToken()));
    }

    @Test
    void semifinalCreatesBothActivePlacementRoundsAtomicallyAndReplaysTogether() {
        var event = completedSemifinalRound("semifinal-follow-ups");
        var created = service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        assertFalse(created.replayed());
        assertEquals(TournamentRound.Type.FINAL, created.finalRound().round().type());
        assertEquals(4, created.finalRound().round().roundNo());
        assertEquals(TournamentRound.Type.THIRD_PLACE, created.thirdPlaceRound().round().type());
        assertEquals(5, created.thirdPlaceRound().round().roundNo());
        for (BracketRoundCreated round : List.of(created.finalRound(), created.thirdPlaceRound())) {
            assertEquals(TournamentRound.Status.ACTIVE, round.round().status());
            assertEquals(2, round.participants().size());
            assertTrue(round.participants().stream().allMatch(p ->
                    p.status() == TournamentRoundParticipant.Status.ACTIVE));
            assertEquals(1, round.matches().size());
            assertEquals(TournamentBracketMatch.Status.SCHEDULED, round.matches().get(0).status());
        }
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx -> tx.round(3).orElseThrow()).status());
        assertEquals(created.finalRound().matches().get(0).participantARegistrationId(),
                created.finalRound().participants().get(0).registrationId());
        assertEquals(created.thirdPlaceRound().matches().get(0).participantARegistrationId(),
                created.thirdPlaceRound().participants().get(0).registrationId());
        var replay = service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        assertTrue(replay.replayed());
        assertEquals(created.finalRound().round(), replay.finalRound().round());
        assertEquals(created.finalRound().matches(), replay.finalRound().matches());
        assertEquals(created.thirdPlaceRound().round(), replay.thirdPlaceRound().round());
        assertEquals(created.thirdPlaceRound().matches(), replay.thirdPlaceRound().matches());
    }

    @Test
    void activeSemifinalFollowUpReplayRejectsFinalEntrantsThatAreNotSemifinalWinners() {
        var event = completedSemifinalRound("active-semifinal-replay-final-entrants-mismatch");
        service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        TournamentService corruptedView = serviceWithMatchReadOverride(event.id(), 4, matches -> {
            TournamentBracketMatch match = matches.get(0);
            List<String> losers = repository.transact(event.id(), tx -> tx.bracketMatches(3).stream()
                    .map(TournamentBracketMatch::loserRegistrationId).toList());
            return List.of(new TournamentBracketMatch(match.id(), match.tournamentId(), match.roundNo(),
                    match.matchOrder(), losers.get(0), losers.get(1), TournamentBracketMatch.Status.SCHEDULED,
                    null, null, null, null, null, null, null, match.createdAt(), match.version()));
        });
        assertCode(INVALID_TRANSITION, () -> corruptedView.createSemifinalFollowUps(
                event.id(), 3, event.organizerToken()));
    }

    @Test
    void activeSemifinalFollowUpReplayRejectsThirdPlaceEntrantsThatAreNotSemifinalLosers() {
        var event = completedSemifinalRound("active-semifinal-replay-third-place-entrants-mismatch");
        service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        TournamentService corruptedView = serviceWithMatchReadOverride(event.id(), 5, matches -> {
            TournamentBracketMatch match = matches.get(0);
            List<String> winners = repository.transact(event.id(), tx -> tx.bracketMatches(3).stream()
                    .map(TournamentBracketMatch::winnerRegistrationId).toList());
            return List.of(new TournamentBracketMatch(match.id(), match.tournamentId(), match.roundNo(),
                    match.matchOrder(), winners.get(0), winners.get(1), TournamentBracketMatch.Status.SCHEDULED,
                    null, null, null, null, null, null, null, match.createdAt(), match.version()));
        });
        assertCode(INVALID_TRANSITION, () -> corruptedView.createSemifinalFollowUps(
                event.id(), 3, event.organizerToken()));
    }

    @Test
    void semifinalFollowUpsReplayAfterCompletedTournamentWhenBothPlacementRoundsAreClosed() {
        var event = completedSemifinalRound("semifinal-follow-ups-terminal-replay");
        service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        Instant endedAt = Instant.parse("2026-12-04T04:00:00Z");
        repository.transact(event.id(), tx -> {
            for (int roundNo : List.of(4, 5)) {
                TournamentRound round = tx.round(roundNo).orElseThrow();
                for (TournamentBracketMatch match : tx.bracketMatches(roundNo)) {
                    String winner = match.participantARegistrationId();
                    String loser = match.participantBRegistrationId();
                    tx.saveBracketMatch(new TournamentBracketMatch(match.id(), event.id(), roundNo,
                            match.matchOrder(), winner, loser, TournamentBracketMatch.Status.COMPLETED,
                            winner, loser, java.util.UUID.randomUUID().toString(), (long) roundNo,
                            1L, endedAt, endedAt, match.createdAt(), match.version() + 1));
                    for (String registrationId : List.of(winner, loser)) {
                        TournamentRoundParticipant standing = tx.roundParticipant(roundNo, registrationId)
                                .orElseThrow();
                        tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), roundNo, registrationId,
                                standing.wins(), registrationId.equals(winner)
                                        ? TournamentRoundParticipant.Status.ADVANCED
                                        : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                                standing.createdAt(), standing.version() + 1));
                    }
                }
                tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                        TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(),
                        round.startedAt(), endedAt, round.version() + 1));
            }
            tx.saveTournament(tx.tournament().orElseThrow().withState(TournamentStatus.COMPLETED, false));
            return null;
        });

        var replay = service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        assertTrue(replay.replayed());
        assertEquals(TournamentRound.Status.CLOSED, replay.finalRound().round().status());
        assertEquals(TournamentRound.Status.CLOSED, replay.thirdPlaceRound().round().status());
        assertEquals(1, replay.finalRound().matches().size());
        assertEquals(1, replay.thirdPlaceRound().matches().size());
    }

    @Test
    void completedSemifinalReplayRejectsMissingResultAndStandingMismatch() {
        var missingResult = completedSemifinalRound("semifinal-replay-missing-result");
        service.createSemifinalFollowUps(missingResult.id(), 3, missingResult.organizerToken());
        completePlacementRounds(missingResult);
        repository.transact(missingResult.id(), tx -> {
            TournamentBracketMatch match = tx.bracketMatches(4).get(0);
            tx.saveBracketMatch(new TournamentBracketMatch(match.id(), match.tournamentId(), match.roundNo(),
                    match.matchOrder(), match.participantARegistrationId(), match.participantBRegistrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null, null, null, null,
                    match.createdAt(), match.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                missingResult.id(), 3, missingResult.organizerToken()));

        var mismatchedStanding = completedSemifinalRound("semifinal-replay-standing-mismatch");
        service.createSemifinalFollowUps(mismatchedStanding.id(), 3, mismatchedStanding.organizerToken());
        completePlacementRounds(mismatchedStanding);
        repository.transact(mismatchedStanding.id(), tx -> {
            TournamentBracketMatch match = tx.bracketMatches(4).get(0);
            TournamentRoundParticipant winner = tx.roundParticipant(4, match.winnerRegistrationId()).orElseThrow();
            tx.saveRoundParticipant(new TournamentRoundParticipant(mismatchedStanding.id(), 4,
                    winner.registrationId(), winner.wins(), TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                    winner.createdAt(), winner.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                mismatchedStanding.id(), 3, mismatchedStanding.organizerToken()));

        var unfinishedThird = completedSemifinalRound("semifinal-replay-unfinished-third");
        service.createSemifinalFollowUps(unfinishedThird.id(), 3, unfinishedThird.organizerToken());
        completePlacementRounds(unfinishedThird);
        repository.transact(unfinishedThird.id(), tx -> {
            TournamentBracketMatch match = tx.bracketMatches(5).get(0);
            tx.saveBracketMatch(new TournamentBracketMatch(match.id(), match.tournamentId(), match.roundNo(),
                    match.matchOrder(), match.participantARegistrationId(), match.participantBRegistrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null, null, null, null,
                    match.createdAt(), match.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                unfinishedThird.id(), 3, unfinishedThird.organizerToken()));
    }

    @Test
    void completedSemifinalReplayRejectsFinalEntrantsThatAreNotSemifinalWinners() {
        var event = completedSemifinalRound("semifinal-replay-final-entrants-mismatch");
        service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        completePlacementRounds(event);

        List<String> semifinalLosers = repository.transact(event.id(), tx -> tx.bracketMatches(3).stream()
                .map(TournamentBracketMatch::loserRegistrationId).toList());
        TournamentService corruptedFinalView = serviceWithPlacementEntrantOverride(event.id(), 4, semifinalLosers);
        assertCode(INVALID_TRANSITION, () -> corruptedFinalView.createSemifinalFollowUps(
                event.id(), 3, event.organizerToken()));
    }

    @Test
    void completedSemifinalReplayRejectsThirdPlaceEntrantsThatAreNotSemifinalLosers() {
        var event = completedSemifinalRound("semifinal-replay-third-entrants-mismatch");
        service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        completePlacementRounds(event);

        List<String> semifinalWinners = repository.transact(event.id(), tx -> tx.bracketMatches(3).stream()
                .map(TournamentBracketMatch::winnerRegistrationId).toList());
        TournamentService corruptedThirdPlaceView = serviceWithPlacementEntrantOverride(event.id(), 5,
                semifinalWinners);
        assertCode(INVALID_TRANSITION, () -> corruptedThirdPlaceView.createSemifinalFollowUps(
                event.id(), 3, event.organizerToken()));
    }

    private TournamentService serviceWithPlacementEntrantOverride(String tournamentId, int roundNo,
            List<String> replacementEntrants) {
        TournamentRepository viewRepository = new TournamentRepository() {
            @Override public <T> T transact(String id,
                    java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(id, tx -> {
                    TournamentRepository.Transaction view = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                            TournamentRepository.Transaction.class.getClassLoader(),
                            new Class<?>[]{TournamentRepository.Transaction.class}, (proxy, method, args) -> {
                                Object result = method.invoke(tx, args);
                                if (args == null || args.length == 0 || !List.of("roundParticipants", "bracketMatches")
                                        .contains(method.getName()) || ((Integer) args[0]) != roundNo) return result;
                                if (method.getName().equals("roundParticipants")) {
                                    List<TournamentRoundParticipant> stored = (List<TournamentRoundParticipant>) result;
                                    TournamentRoundParticipant first = stored.get(0);
                                    TournamentRoundParticipant second = stored.get(1);
                                    return List.of(
                                            new TournamentRoundParticipant(tournamentId, roundNo,
                                                    replacementEntrants.get(0), first.wins(),
                                                    TournamentRoundParticipant.Status.ADVANCED,
                                                    first.createdAt(), first.version() + 1),
                                            new TournamentRoundParticipant(tournamentId, roundNo,
                                                    replacementEntrants.get(1), second.wins(),
                                                    TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                                                    second.createdAt(), second.version() + 1));
                                }
                                if (method.getName().equals("bracketMatches")) {
                                    List<TournamentBracketMatch> stored = (List<TournamentBracketMatch>) result;
                                    TournamentBracketMatch match = stored.get(0);
                                    return List.of(new TournamentBracketMatch(match.id(), match.tournamentId(),
                                            match.roundNo(), match.matchOrder(), replacementEntrants.get(0),
                                            replacementEntrants.get(1), TournamentBracketMatch.Status.COMPLETED,
                                            replacementEntrants.get(0), replacementEntrants.get(1),
                                            match.publicGameId(), match.gameId(), match.resultGameVersion(),
                                            match.resultGameEndedAt(), match.resultConsumedAt(), match.createdAt(),
                                            match.version() + 1));
                                }
                                return result;
                            });
                    return work.apply(view);
                });
            }
        };
        return new TournamentService(viewRepository, games, new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-04T03:00:00Z"), ZoneOffset.UTC));
    }

    private TournamentService serviceWithMatchReadOverride(String tournamentId, int roundNo,
            java.util.function.UnaryOperator<List<TournamentBracketMatch>> override) {
        TournamentRepository viewRepository = new TournamentRepository() {
            @Override public <T> T transact(String id, java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(id, tx -> {
                    TournamentRepository.Transaction view = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                            TournamentRepository.Transaction.class.getClassLoader(),
                            new Class<?>[]{TournamentRepository.Transaction.class}, (proxy, method, args) -> {
                                Object result = method.invoke(tx, args);
                                if (method.getName().equals("bracketMatches") && ((Integer) args[0]) == roundNo)
                                    return override.apply((List<TournamentBracketMatch>) result);
                                return result;
                            });
                    return work.apply(view);
                });
            }
        };
        return new TournamentService(viewRepository, games, new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-04T03:00:00Z"), ZoneOffset.UTC));
    }

    private void completePlacementRounds(TournamentViews.Created event) {
        Instant endedAt = Instant.parse("2026-12-04T04:00:00Z");
        repository.transact(event.id(), tx -> {
            for (int roundNo : List.of(4, 5)) {
                TournamentRound round = tx.round(roundNo).orElseThrow();
                TournamentBracketMatch match = tx.bracketMatches(roundNo).get(0);
                String winner = match.participantARegistrationId();
                String loser = match.participantBRegistrationId();
                tx.saveBracketMatch(new TournamentBracketMatch(match.id(), event.id(), roundNo,
                        match.matchOrder(), winner, loser, TournamentBracketMatch.Status.COMPLETED,
                        winner, loser, java.util.UUID.randomUUID().toString(), (long) roundNo,
                        1L, endedAt, endedAt, match.createdAt(), match.version() + 1));
                for (String registrationId : List.of(winner, loser)) {
                    TournamentRoundParticipant standing = tx.roundParticipant(roundNo, registrationId)
                            .orElseThrow();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), roundNo, registrationId,
                            standing.wins(), registrationId.equals(winner)
                                    ? TournamentRoundParticipant.Status.ADVANCED
                                    : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                            standing.createdAt(), standing.version() + 1));
                }
                tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                        TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(),
                        round.startedAt(), endedAt, round.version() + 1));
            }
            tx.saveTournament(tx.tournament().orElseThrow().withState(TournamentStatus.COMPLETED, false));
            return null;
        });
    }

    @Test
    void semifinalFollowUpsRejectCompletedTournamentWithoutBothExistingRounds() {
        var noRounds = completedSemifinalRound("semifinal-follow-ups-completed-no-rounds");
        repository.transact(noRounds.id(), tx -> {
            tx.saveTournament(tx.tournament().orElseThrow().withState(TournamentStatus.COMPLETED, false));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                noRounds.id(), 3, noRounds.organizerToken()));

        var partial = completedSemifinalRound("semifinal-follow-ups-completed-partial");
        service.createSemifinalFollowUps(partial.id(), 3, partial.organizerToken());
        repository.transact(partial.id(), tx -> {
            tx.saveRound(new TournamentRound(partial.id(), 4, TournamentRound.Type.FINAL,
                    TournamentRound.Status.CLOSED, 1, null, Instant.parse("2026-12-04T03:00:00Z"),
                    Instant.parse("2026-12-04T04:00:00Z"), 1));
            tx.saveTournament(tx.tournament().orElseThrow().withState(TournamentStatus.COMPLETED, false));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                partial.id(), 3, partial.organizerToken()));
    }

    @Test
    void semifinalFollowUpsRejectUnauthorizedIncompleteWrongStandingAndPartialRoutes() {
        var unauthorized = completedSemifinalRound("semifinal-follow-ups-auth");
        assertCode(FORBIDDEN, () -> service.createSemifinalFollowUps(unauthorized.id(), 3, "wrong-manager"));

        var incomplete = completedSemifinalRound("semifinal-follow-ups-incomplete");
        repository.transact(incomplete.id(), tx -> {
            var match = tx.bracketMatches(3).get(0);
            tx.saveBracketMatch(new TournamentBracketMatch(match.id(), match.tournamentId(), match.roundNo(),
                    match.matchOrder(), match.participantARegistrationId(), match.participantBRegistrationId(),
                    TournamentBracketMatch.Status.ACTIVE, null, null, match.publicGameId(), match.gameId(),
                    null, null, null, match.createdAt(), match.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                incomplete.id(), 3, incomplete.organizerToken()));

        var wrongStanding = completedSemifinalRound("semifinal-follow-ups-standing");
        repository.transact(wrongStanding.id(), tx -> {
            var participant = tx.roundParticipants(3).get(0);
            tx.saveRoundParticipant(new TournamentRoundParticipant(wrongStanding.id(), 3,
                    participant.registrationId(), participant.wins(), TournamentRoundParticipant.Status.ELIMINATED,
                    participant.createdAt(), participant.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                wrongStanding.id(), 3, wrongStanding.organizerToken()));

        var partial = completedSemifinalRound("semifinal-follow-ups-partial");
        repository.transact(partial.id(), tx -> {
            Instant now = Instant.parse("2026-12-04T03:00:00Z");
            tx.saveRound(new TournamentRound(partial.id(), 4, TournamentRound.Type.FINAL,
                    TournamentRound.Status.ACTIVE, 1, null, now, null, 0));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createSemifinalFollowUps(
                partial.id(), 3, partial.organizerToken()));
    }

    @Test
    void semifinalFollowUpsConcurrentReplayAndFailureRollbackKeepBothRoutesTogether() throws Exception {
        var concurrent = completedSemifinalRound("semifinal-follow-ups-concurrent");
        var ready = new CountDownLatch(6);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(6);
        try {
            var futures = java.util.stream.IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
                ready.countDown();
                start.await();
                return service.createSemifinalFollowUps(concurrent.id(), 3, concurrent.organizerToken());
            })).toList();
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            var results = new ArrayList<TournamentService.SemifinalFollowUps>();
            for (var future : futures) results.add(future.get(5, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter(result -> !result.replayed()).count());
            boolean bothRoundsPersisted = repository.transact(concurrent.id(), tx -> Boolean.valueOf(tx.round(4).isPresent()
                    && tx.round(5).isPresent() && tx.bracketMatches(4).size() == 1
                    && tx.bracketMatches(5).size() == 1)).booleanValue();
            assertTrue(bothRoundsPersisted);
        } finally {
            pool.shutdownNow();
        }

        var rollback = completedSemifinalRound("semifinal-follow-ups-rollback");
        var savedMatches = new java.util.concurrent.atomic.AtomicInteger();
        TournamentRepository failingRepository = new TournamentRepository() {
            @Override public <T> T transact(String tournamentId,
                    java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(tournamentId, tx -> {
                    TournamentRepository.Transaction failing = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                            TournamentRepository.Transaction.class.getClassLoader(),
                            new Class<?>[]{TournamentRepository.Transaction.class}, (proxy, method, args) -> {
                                if (method.getName().equals("saveBracketMatch") && savedMatches.incrementAndGet() == 2)
                                    throw new IllegalStateException("third-place match insert failed");
                                try { return method.invoke(tx, args); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
                    return work.apply(failing);
                });
            }
        };
        var failingService = new TournamentService(failingRepository, games,
                new java.security.SecureRandom(), Clock.fixed(Instant.parse("2026-12-04T03:00:00Z"), ZoneOffset.UTC));
        assertThrows(IllegalStateException.class, () -> failingService.createSemifinalFollowUps(
                rollback.id(), 3, rollback.organizerToken()));
        assertEquals(TournamentRound.Status.ACTIVE, repository.transact(rollback.id(), tx -> tx.round(3).orElseThrow()).status());
        boolean rollbackLeftNoPartialRounds = repository.transact(rollback.id(), tx -> Boolean.valueOf(tx.round(4).isEmpty() && tx.round(5).isEmpty()
                && tx.roundParticipants(4).isEmpty() && tx.roundParticipants(5).isEmpty()
                && tx.bracketMatches(4).isEmpty() && tx.bracketMatches(5).isEmpty())).booleanValue();
        assertTrue(rollbackLeftNoPartialRounds);
    }

    @Test
    void nextBracketRoundRejectsWrongRoundIncompleteResultsAndMissingAdvancedEntrants() {
        var invalidRound = closedRoundWithQualifiers("next-invalid-round", 4, 4);
        service.createRoundTwoBracket(invalidRound.id(), invalidRound.organizerToken());
        assertCode(INVALID_REQUEST, () -> service.createNextBracketRound(invalidRound.id(), 1,
                invalidRound.organizerToken()));
        assertCode(NOT_FOUND, () -> service.createNextBracketRound(invalidRound.id(), 3,
                invalidRound.organizerToken()));
        assertCode(FORBIDDEN, () -> service.createNextBracketRound(invalidRound.id(), 2, "wrong-manager"));
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(invalidRound.id(), 2,
                invalidRound.organizerToken()));

        var noAdvanced = completedBracketRound("next-no-advanced", 4);
        repository.transact(noAdvanced.id(), tx -> {
            for (TournamentRoundParticipant participant : tx.roundParticipants(2))
                tx.saveRoundParticipant(new TournamentRoundParticipant(noAdvanced.id(), 2,
                        participant.registrationId(), 0, TournamentRoundParticipant.Status.ELIMINATED,
                        participant.createdAt(), participant.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(noAdvanced.id(), 2,
                noAdvanced.organizerToken()));
    }

    @Test
    void nextBracketRoundRejectsSemifinalAndPreservesFinalRoundTwoCompatibility() {
        var semifinal = completedBracketRound("next-semifinal", 8);
        repository.transact(semifinal.id(), tx -> {
            TournamentRound round = tx.round(2).orElseThrow();
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), TournamentRound.Type.SEMIFINAL,
                    round.status(), round.targetQualifiers(), round.deadlineAt(), round.startedAt(), round.endedAt(),
                    round.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(semifinal.id(), 2,
                semifinal.organizerToken()));

        var legacy = closedRoundWithQualifiers("round-two-legacy-still-works", 2, 2);
        assertEquals(2, service.createRoundTwoBracket(legacy.id(), legacy.organizerToken()).round().roundNo());
    }

    @Test
    void nextBracketRoundDoesNotReplayThirdPlaceAsProgressionAfterFinal() {
        var event = completedSemifinalRound("next-final-does-not-replay-third-place");
        service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());

        assertCode(INVALID_TRANSITION, () -> service.createNextBracketRound(event.id(), 4,
                event.organizerToken()));
        assertEquals(TournamentRound.Type.FINAL,
                repository.transact(event.id(), tx -> tx.round(4).orElseThrow()).type());
        assertEquals(TournamentRound.Type.THIRD_PLACE,
                repository.transact(event.id(), tx -> tx.round(5).orElseThrow()).type());
    }

    @Test
    void nextBracketRoundIsSerializedAndRollsBackPreviousClosureOnFailure() throws Exception {
        var concurrent = completedBracketRound("next-concurrent", 8);
        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(8);
        try {
            var calls = java.util.stream.IntStream.range(0, 8).mapToObj(i -> (Callable<BracketRoundCreated>) () -> {
                ready.countDown();
                start.await();
                return service.createNextBracketRound(concurrent.id(), 2, concurrent.organizerToken());
            }).toList();
            var futures = calls.stream().map(pool::submit).toList();
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            List<BracketRoundCreated> results = new ArrayList<>();
            for (var future : futures) results.add(future.get(5, TimeUnit.SECONDS));
            assertEquals(1L, results.stream().filter(result -> !result.replayed()).count());
            long createdEventCount = repository.transact(concurrent.id(), tx -> tx.tournamentEvents().stream()
                    .filter(event -> event.action().equals("BRACKET_ROUND_CREATED")
                            && event.entityId().equals("3")).count());
            assertEquals(1L, createdEventCount);
        } finally {
            pool.shutdownNow();
        }

        var rollback = completedBracketRound("next-rollback", 8);
        java.util.concurrent.atomic.AtomicInteger savedMatches = new java.util.concurrent.atomic.AtomicInteger();
        TournamentRepository failingRepository = new TournamentRepository() {
            @Override public <T> T transact(String tournamentId,
                    java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(tournamentId, tx -> {
                    TournamentRepository.Transaction failing = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                            TournamentRepository.Transaction.class.getClassLoader(),
                            new Class<?>[]{TournamentRepository.Transaction.class}, (proxy, method, args) -> {
                                if (method.getName().equals("saveBracketMatch") && savedMatches.incrementAndGet() == 2)
                                    throw new IllegalStateException("second next-round match failed");
                                try { return method.invoke(tx, args); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
                    return work.apply(failing);
                });
            }
        };
        TournamentService failingService = new TournamentService(failingRepository, games,
                new java.security.SecureRandom(), Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));
        assertThrows(IllegalStateException.class, () -> failingService.createNextBracketRound(
                rollback.id(), 2, rollback.organizerToken()));
        assertEquals(TournamentRound.Status.ACTIVE, repository.transact(rollback.id(), tx -> tx.round(2).orElseThrow()).status());
        boolean roundAbsent = repository.transact(rollback.id(), tx -> tx.round(3).isEmpty());
        boolean participantsAbsent = repository.transact(rollback.id(), tx -> tx.roundParticipants(3).isEmpty());
        boolean matchesAbsent = repository.transact(rollback.id(), tx -> tx.bracketMatches(3).isEmpty());
        assertTrue(roundAbsent);
        assertTrue(participantsAbsent);
        assertTrue(matchesAbsent);
    }

    @Test
    void bracketGameCreationUsesRuleSnapshotAndRetriesTheSamePublicGame() {
        var event = closedRoundWithQualifiers("bracket-game-create", 2, 2);
        var bracket = service.createRoundTwoBracket(event.id(), event.organizerToken());
        TournamentBracketMatch scheduled = bracket.matches().get(0);

        BracketGameStarted created = service.createOrRecoverBracketGame(event.id(), 2, scheduled.id(),
                event.organizerToken());
        assertFalse(created.replayed());
        assertEquals(TournamentBracketMatch.Status.ACTIVE, created.status());
        assertEquals(scheduled.id(), created.matchId());

        var identity = games.findTournamentBracketGameIdentityByMatchId(java.util.UUID.fromString(scheduled.id()));
        assertNotNull(identity);
        assertEquals(created.publicGameId(), identity.publicGameId());
        var game = games.findById(created.publicGameId());
        Tournament tournament = repository.transact(event.id(), TournamentRepository.Transaction::tournament).orElseThrow();
        assertEquals(tournament.rules().piecesPerTeam(), game.piecesPerTeam);
        assertEquals(2, game.teams.size());
        assertEquals(1, game.teams.get(0).participantCapacity);
        assertEquals(1, game.teams.get(1).participantCapacity);

        BracketGameStarted replay = service.createOrRecoverBracketGame(event.id(), 2, scheduled.id(),
                event.organizerToken());
        assertTrue(replay.replayed());
        assertEquals(created.publicGameId(), replay.publicGameId());
        long createdEventCount = repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                .filter(e -> e.action().equals("BRACKET_GAME_CREATED")).count());
        assertEquals(1L, createdEventCount);
    }

    @Test
    void bracketResultUsesFixedSlotsAndCompletesTwoEntrantFinalExactlyOnce() {
        BracketFixture fixture = activeBracketFixture("bracket-result-normal");
        var match = fixture.match();
        finishTournamentGame(match.publicGameId(), 2, 1); // T2 is B and wins.
        long beforeEvents = repository.transact(fixture.event().id(), tx -> (long) tx.tournamentEvents().size());

        TournamentBracketMatch completed = service.consumeBracketMatchResult(fixture.event().id(), 2,
                match.id(), capabilityFor(fixture.event().id(), match.participantARegistrationId(), "bracket-result-normal"));

        assertEquals(TournamentBracketMatch.Status.COMPLETED, completed.status());
        assertEquals(match.participantBRegistrationId(), completed.winnerRegistrationId());
        assertEquals(match.participantARegistrationId(), completed.loserRegistrationId());
        assertEquals(Long.valueOf(games.findById(match.publicGameId()).version), completed.resultGameVersion());
        assertNotNull(completed.resultGameEndedAt());
        assertNotNull(completed.resultConsumedAt());
        assertEquals(match.version() + 1, completed.version());
        assertEquals(TournamentRoundParticipant.Status.ADVANCED, repository.transact(fixture.event().id(), tx ->
                tx.roundParticipant(2, completed.winnerRegistrationId()).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH, repository.transact(fixture.event().id(), tx ->
                tx.roundParticipant(2, completed.loserRegistrationId()).orElseThrow().status()));
        long consumedEvents = repository.transact(fixture.event().id(), tx -> tx.tournamentEvents().stream()
                .filter(event -> event.action().equals("BRACKET_MATCH_RESULT_CONSUMED")).count());
        assertEquals(1L, consumedEvents);
        assertEquals(TournamentStatus.COMPLETED, repository.transact(fixture.event().id(),
                TournamentRepository.Transaction::tournament).orElseThrow().status());
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(fixture.event().id(), tx ->
                tx.round(2).orElseThrow().status()), "the final match closes the placement round");

        long afterEvents = repository.transact(fixture.event().id(), tx -> (long) tx.tournamentEvents().size());
        TournamentBracketMatch replay = service.consumeBracketMatchResult(fixture.event().id(), 2,
                match.id(), capabilityFor(fixture.event().id(), match.participantBRegistrationId(), "bracket-result-normal"));
        assertEquals(completed, replay);
        assertEquals(beforeEvents + 2, afterEvents);
        long replayEvents = repository.transact(fixture.event().id(), tx -> (long) tx.tournamentEvents().size());
        assertEquals(afterEvents, replayEvents);
    }

    @Test
    void twoEntrantFinalCompletesTournamentAndPersistsFirstAndSecondPlaceIdempotently() {
        String seed = "completion-two";
        var event = closedRoundWithQualifiers(seed, 2, 2);
        TournamentBracketMatch finalMatch = service.createRoundTwoBracket(event.id(), event.organizerToken())
                .matches().get(0);
        playAndConsumeBracketMatch(event, finalMatch, seed, 2, 1);

        Tournament completed = repository.transact(event.id(), TournamentRepository.Transaction::tournament).orElseThrow();
        assertEquals(TournamentStatus.COMPLETED, completed.status());
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx ->
                tx.round(finalMatch.roundNo()).orElseThrow().status()));
        List<TournamentFinalStanding> standings = repository.transact(event.id(),
                TournamentRepository.Transaction::finalStandings);
        assertEquals(2, standings.size());
        assertEquals(finalMatch.participantBRegistrationId(), standings.stream()
                .filter(row -> Integer.valueOf(1).equals(row.finalRank())).findFirst().orElseThrow().registrationId());
        assertEquals(finalMatch.participantARegistrationId(), standings.stream()
                .filter(row -> Integer.valueOf(2).equals(row.finalRank())).findFirst().orElseThrow().registrationId());
        assertEquals(1L, repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                .filter(row -> row.action().equals("TOURNAMENT_COMPLETED")).count()).longValue());
        assertEquals(2, service.managerBracket(event.id(), event.organizerToken()).finalStandings().size());

        service.consumeBracketMatchResult(event.id(), finalMatch.roundNo(), finalMatch.id(),
                capabilityFor(event.id(), finalMatch.participantARegistrationId(), seed));
        assertEquals(1L, repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                .filter(row -> row.action().equals("TOURNAMENT_COMPLETED")).count()).longValue());
    }

    @Test
    void semifinalFinalWaitsForThirdPlaceAndStoresAllFourRanksAtomically() {
        String seed = "completion-four";
        var event = completedSemifinalRound(seed);
        TournamentService.SemifinalFollowUps followUps = service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        TournamentBracketMatch finalMatch = followUps.finalRound().matches().get(0);
        TournamentBracketMatch thirdMatch = followUps.thirdPlaceRound().matches().get(0);

        playAndConsumeBracketMatch(event, finalMatch, seed, 1, 2);
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, repository.transact(event.id(),
                TournamentRepository.Transaction::tournament).orElseThrow().status());
        assertTrue(repository.transact(event.id(), TournamentRepository.Transaction::finalStandings).isEmpty());
        assertEquals(TournamentRound.Status.ACTIVE, repository.transact(event.id(), tx ->
                tx.round(thirdMatch.roundNo()).orElseThrow().status()));

        playAndConsumeBracketMatch(event, thirdMatch, seed, 2, 1);
        assertEquals(TournamentStatus.COMPLETED, repository.transact(event.id(),
                TournamentRepository.Transaction::tournament).orElseThrow().status());
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx ->
                tx.round(finalMatch.roundNo()).orElseThrow().status()));
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx ->
                tx.round(thirdMatch.roundNo()).orElseThrow().status()));
        List<TournamentFinalStanding> standings = repository.transact(event.id(),
                TournamentRepository.Transaction::finalStandings);
        assertEquals(8, standings.size());
        TournamentBracketMatch finalResult = repository.transact(event.id(), tx ->
                tx.bracketMatch(finalMatch.roundNo(), finalMatch.id()).orElseThrow());
        TournamentBracketMatch thirdResult = repository.transact(event.id(), tx ->
                tx.bracketMatch(thirdMatch.roundNo(), thirdMatch.id()).orElseThrow());
        assertEquals(finalResult.winnerRegistrationId(), standings.stream()
                .filter(row -> Integer.valueOf(1).equals(row.finalRank())).findFirst().orElseThrow().registrationId());
        assertEquals(finalResult.loserRegistrationId(), standings.stream()
                .filter(row -> Integer.valueOf(2).equals(row.finalRank())).findFirst().orElseThrow().registrationId());
        assertEquals(thirdResult.winnerRegistrationId(), standings.stream()
                .filter(row -> Integer.valueOf(3).equals(row.finalRank())).findFirst().orElseThrow().registrationId());
        assertEquals(thirdResult.loserRegistrationId(), standings.stream()
                .filter(row -> Integer.valueOf(4).equals(row.finalRank())).findFirst().orElseThrow().registrationId());
        assertEquals(4L, standings.stream().filter(row -> row.finalRank() == null).count());
        assertTrue(standings.stream().allMatch(row -> row.roundOneWins() == 3));
        assertEquals(1L, repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                .filter(row -> row.action().equals("TOURNAMENT_COMPLETED")).count()).longValue());
        assertEquals(8, service.participantBracket(event.id(), key(seed + "-0")).finalStandings().size());

        TournamentService.SemifinalFollowUps replay = service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        assertTrue(replay.replayed());
        assertEquals(1L, repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                .filter(row -> row.action().equals("TOURNAMENT_COMPLETED")).count()).longValue());
    }

    @Test
    void semifinalCompletionRejectsMissingThirdPlaceRoundAndRollsBackFinalResult() {
        String seed = "completion-four-missing-third-place";
        var event = completedSemifinalRound(seed);
        TournamentService.SemifinalFollowUps followUps = service.createSemifinalFollowUps(event.id(), 3, event.organizerToken());
        TournamentBracketMatch finalMatch = followUps.finalRound().matches().get(0);
        service.createOrRecoverBracketGame(event.id(), finalMatch.roundNo(), finalMatch.id(), event.organizerToken());
        TournamentBracketMatch activeFinal = repository.transact(event.id(), tx ->
                tx.bracketMatch(finalMatch.roundNo(), finalMatch.id()).orElseThrow());
        finishTournamentGame(activeFinal.publicGameId(), 1, 2);

        TournamentRepository missingThirdPlaceView = (TournamentRepository) Proxy.newProxyInstance(
                TournamentRepository.class.getClassLoader(), new Class<?>[] { TournamentRepository.class },
                (proxy, method, args) -> {
                    if (!method.getName().equals("transact")) {
                        try { return method.invoke(repository, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    }
                    @SuppressWarnings("unchecked")
                    java.util.function.Function<TournamentRepository.Transaction, Object> work =
                            (java.util.function.Function<TournamentRepository.Transaction, Object>) args[1];
                    return repository.transact((String) args[0], tx -> {
                        TournamentRepository.Transaction filtered = (TournamentRepository.Transaction) Proxy
                                .newProxyInstance(TournamentRepository.Transaction.class.getClassLoader(),
                                        new Class<?>[] { TournamentRepository.Transaction.class },
                                        (transactionProxy, transactionMethod, transactionArgs) -> {
                                            try {
                                                Object value = transactionMethod.invoke(tx, transactionArgs);
                                                if (transactionMethod.getName().equals("rounds")) {
                                                    @SuppressWarnings("unchecked")
                                                    List<TournamentRound> rounds = (List<TournamentRound>) value;
                                                    return rounds.stream().filter(round ->
                                                            round.type() != TournamentRound.Type.THIRD_PLACE).toList();
                                                }
                                                return value;
                                            } catch (InvocationTargetException failure) {
                                                throw failure.getCause();
                                            }
                                        });
                        return work.apply(filtered);
                    });
                });
        TournamentService corruptedViewService = new TournamentService(missingThirdPlaceView, games);
        assertCode(INVALID_TRANSITION, () -> corruptedViewService.consumeBracketMatchResult(event.id(),
                activeFinal.roundNo(), activeFinal.id(),
                capabilityFor(event.id(), activeFinal.participantARegistrationId(), seed)));

        assertEquals(TournamentStatus.REGISTRATION_CLOSED, repository.transact(event.id(),
                TournamentRepository.Transaction::tournament).orElseThrow().status());
        assertEquals(TournamentBracketMatch.Status.ACTIVE, repository.transact(event.id(), tx ->
                tx.bracketMatch(activeFinal.roundNo(), activeFinal.id()).orElseThrow().status()));
        assertTrue(repository.transact(event.id(), TournamentRepository.Transaction::finalStandings).isEmpty());
        assertEquals(0L, repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                .filter(row -> row.action().equals("TOURNAMENT_COMPLETED")).count()).longValue());
    }

    @Test
    void threeEntrantKnockoutLeavesLowerEliminationUnrankedButStoresItsMatchFacts() {
        String seed = "completion-three";
        var event = closedRoundWithQualifiers(seed, 3, 3);
        TournamentBracketMatch openingMatch = service.createRoundTwoBracket(event.id(), event.organizerToken())
                .matches().stream().filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED)
                .findFirst().orElseThrow();
        playAndConsumeBracketMatch(event, openingMatch, seed, 1, 2);
        TournamentBracketMatch finalMatch = service.createNextBracketRound(event.id(), 2, event.organizerToken())
                .matches().stream().filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED)
                .findFirst().orElseThrow();
        playAndConsumeBracketMatch(event, finalMatch, seed, 1, 2);

        assertEquals(TournamentStatus.COMPLETED, repository.transact(event.id(),
                TournamentRepository.Transaction::tournament).orElseThrow().status());
        List<TournamentFinalStanding> standings = repository.transact(event.id(),
                TournamentRepository.Transaction::finalStandings);
        assertEquals(3, standings.size());
        TournamentFinalStanding lower = standings.stream().filter(row -> row.finalRank() == null)
                .findFirst().orElseThrow();
        TournamentBracketMatch openingResult = repository.transact(event.id(), tx ->
                tx.bracketMatch(openingMatch.roundNo(), openingMatch.id()).orElseThrow());
        assertEquals(openingResult.loserRegistrationId(), lower.registrationId());
        assertEquals(Integer.valueOf(2), lower.eliminationRoundNo());
        assertEquals(openingResult.id(), lower.eliminationMatchId());
        assertEquals(2L, standings.stream().filter(row -> row.finalRank() != null).count());
    }

    private void playAndConsumeBracketMatch(TournamentViews.Created event, TournamentBracketMatch scheduled,
            String capabilitySeed, int t1Rank, int t2Rank) {
        service.createOrRecoverBracketGame(event.id(), scheduled.roundNo(), scheduled.id(), event.organizerToken());
        TournamentBracketMatch active = repository.transact(event.id(), tx ->
                tx.bracketMatch(scheduled.roundNo(), scheduled.id()).orElseThrow());
        finishTournamentGame(active.publicGameId(), t1Rank, t2Rank);
        service.consumeBracketMatchResult(event.id(), active.roundNo(), active.id(),
                capabilityFor(event.id(), active.participantARegistrationId(), capabilitySeed));
    }

    @Test
    void bracketResultRejectsOutsiderUnfinishedInvalidRanksAndWrongRoster() {
        BracketFixture fixture = activeBracketFixture("bracket-result-reject");
        String outsiderRegistration = repository.transact(fixture.event().id(), tx -> tx.registrations().stream()
                .map(TournamentRegistration::id)
                .filter(id -> !fixture.match().containsParticipant(id)).findFirst().orElseThrow());
        String outsider = capabilityFor(fixture.event().id(), outsiderRegistration, "bracket-result-reject");
        assertCode(FORBIDDEN, () -> service.consumeBracketMatchResult(fixture.event().id(), 2,
                fixture.match().id(), outsider));
        assertCode(INVALID_TRANSITION, () -> service.consumeBracketMatchResult(fixture.event().id(), 2,
                fixture.match().id(), capabilityFor(fixture.event().id(), fixture.match().participantARegistrationId(),
                        "bracket-result-reject")));

        finishTournamentGame(fixture.match().publicGameId(), 1, 1);
        assertCode(INVALID_TRANSITION, () -> service.consumeBracketMatchResult(fixture.event().id(), 2,
                fixture.match().id(), capabilityFor(fixture.event().id(), fixture.match().participantARegistrationId(),
                        "bracket-result-reject")));

        GameState wrongRoster = games.findById(fixture.match().publicGameId());
        wrongRoster.status = "PLAYING";
        games.save(wrongRoster);
        wrongRoster.status = "FINISHED";
        wrongRoster.teams.get(0).participants.set(0, "Not the A participant");
        games.save(wrongRoster);
        assertCode(INVALID_TRANSITION, () -> service.consumeBracketMatchResult(fixture.event().id(), 2,
                fixture.match().id(), capabilityFor(fixture.event().id(), fixture.match().participantARegistrationId(),
                        "bracket-result-reject")));
        assertEquals(TournamentBracketMatch.Status.ACTIVE, repository.transact(fixture.event().id(), tx ->
                tx.bracketMatch(2, fixture.match().id()).orElseThrow().status()));
        boolean noResultEvent = repository.transact(fixture.event().id(), tx -> Boolean.valueOf(tx.tournamentEvents().stream()
                .noneMatch(event -> event.action().equals("BRACKET_MATCH_RESULT_CONSUMED"))));
        assertTrue(noResultEvent);
    }

    @Test
    void bracketResultRejectsMismatchedBracketPublicAndPersistedGameIdentities() {
        for (String mismatch : List.of("bracket", "public", "persisted")) {
            BracketFixture fixture = activeBracketFixture("bracket-result-identity-" + mismatch);
            TournamentBracketMatch match = fixture.match();
            finishTournamentGame(match.publicGameId(), 1, 2);
            var identity = games.findTournamentBracketGameIdentityByMatchId(
                    java.util.UUID.fromString(match.id()));
            var mismatchedIdentity = switch (mismatch) {
                case "bracket" -> new com.onbrid.yutmaru.storage.GameRepository.TournamentBracketGameIdentity(
                        java.util.UUID.randomUUID(), identity.publicGameId(), identity.persistedGameId());
                case "public" -> new com.onbrid.yutmaru.storage.GameRepository.TournamentBracketGameIdentity(
                        identity.bracketMatchId(), key("wrong-public-game"), identity.persistedGameId());
                case "persisted" -> new com.onbrid.yutmaru.storage.GameRepository.TournamentBracketGameIdentity(
                        identity.bracketMatchId(), identity.publicGameId(), identity.persistedGameId() + 1);
                default -> throw new AssertionError("unknown identity mismatch: " + mismatch);
            };
            com.onbrid.yutmaru.storage.GameRepository mismatchedGames =
                    (com.onbrid.yutmaru.storage.GameRepository) Proxy.newProxyInstance(
                            com.onbrid.yutmaru.storage.GameRepository.class.getClassLoader(),
                            new Class<?>[] { com.onbrid.yutmaru.storage.GameRepository.class }, (proxy, method, args) -> {
                                if (method.getName().equals("findTournamentBracketGameIdentityByMatchId"))
                                    return mismatchedIdentity;
                                try { return method.invoke(games, args); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
            TournamentService mismatchedIdentityService = new TournamentService(repository, mismatchedGames);

            assertCode(INVALID_TRANSITION, () -> mismatchedIdentityService.consumeBracketMatchResult(
                    fixture.event().id(), 2, match.id(), capabilityFor(fixture.event().id(),
                            match.participantARegistrationId(), "bracket-result-identity-" + mismatch)));
            assertEquals(TournamentBracketMatch.Status.ACTIVE, repository.transact(fixture.event().id(), tx ->
                    tx.bracketMatch(2, match.id()).orElseThrow().status()), mismatch);
            boolean participantsRemainActive = repository.transact(fixture.event().id(), tx -> Boolean.valueOf(
                    tx.roundParticipants(2).stream()
                            .allMatch(participant -> participant.status() == TournamentRoundParticipant.Status.ACTIVE)));
            assertTrue(participantsRemainActive, mismatch);
            long resultEvents = repository.transact(fixture.event().id(), tx -> Long.valueOf(tx.tournamentEvents().stream()
                    .filter(event -> event.action().equals("BRACKET_MATCH_RESULT_CONSUMED")).count()));
            assertEquals(0L, resultEvents, mismatch);
        }
    }

    @Test
    void bracketResultRejectsMissingSnapshotAndRollsBackAllTournamentWritesOnAuditFailure() {
        BracketFixture missingFixture = activeBracketFixture("bracket-result-missing");
        finishTournamentGame(missingFixture.match().publicGameId(), 1, 2);
        com.onbrid.yutmaru.storage.GameRepository missingSnapshotGames = (com.onbrid.yutmaru.storage.GameRepository)
                Proxy.newProxyInstance(com.onbrid.yutmaru.storage.GameRepository.class.getClassLoader(),
                        new Class<?>[] { com.onbrid.yutmaru.storage.GameRepository.class }, (proxy, method, args) -> {
                            if (method.getName().equals("findFinishedTournamentBracketGameSnapshot"))
                                throw new com.onbrid.yutmaru.storage.GameRepository.TournamentGameSnapshotException(
                                        com.onbrid.yutmaru.storage.GameRepository.TournamentGameSnapshotFailure.IDENTITY_MISMATCH,
                                        "missing snapshot");
                            try { return method.invoke(games, args); }
                            catch (InvocationTargetException failure) { throw failure.getCause(); }
                        });
        TournamentService missingSnapshotService = new TournamentService(repository, missingSnapshotGames);
        assertCode(INVALID_TRANSITION, () -> missingSnapshotService.consumeBracketMatchResult(missingFixture.event().id(),
                2, missingFixture.match().id(), capabilityFor(missingFixture.event().id(),
                        missingFixture.match().participantARegistrationId(), "bracket-result-missing")));

        BracketFixture rollbackFixture = activeBracketFixture("bracket-result-rollback");
        finishTournamentGame(rollbackFixture.match().publicGameId(), 1, 2);
        TournamentRepository failingRepository = new TournamentRepository() {
            @Override public <T> T transact(String id, java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(id, tx -> {
                    TournamentRepository.Transaction failing = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                            TournamentRepository.Transaction.class.getClassLoader(),
                            new Class<?>[] { TournamentRepository.Transaction.class }, (proxy, method, args) -> {
                                if (method.getName().equals("appendEvent")
                                        && ((TournamentEvent) args[0]).action().equals("BRACKET_MATCH_RESULT_CONSUMED"))
                                    throw new IllegalStateException("audit write failed");
                                try { return method.invoke(tx, args); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
                    return work.apply(failing);
                });
            }
        };
        TournamentService failingService = new TournamentService(failingRepository, games);
        assertThrows(IllegalStateException.class, () -> failingService.consumeBracketMatchResult(
                rollbackFixture.event().id(), 2, rollbackFixture.match().id(), capabilityFor(rollbackFixture.event().id(),
                        rollbackFixture.match().participantARegistrationId(), "bracket-result-rollback")));
        assertEquals(TournamentBracketMatch.Status.ACTIVE, repository.transact(rollbackFixture.event().id(), tx ->
                tx.bracketMatch(2, rollbackFixture.match().id()).orElseThrow().status()));
        boolean participantsUnchanged = repository.transact(rollbackFixture.event().id(), tx -> Boolean.valueOf(
                tx.roundParticipants(2).stream()
                        .allMatch(participant -> participant.status() == TournamentRoundParticipant.Status.ACTIVE)));
        boolean auditUnchanged = repository.transact(rollbackFixture.event().id(), tx -> Boolean.valueOf(
                tx.tournamentEvents().stream().noneMatch(event -> event.action()
                        .equals("BRACKET_MATCH_RESULT_CONSUMED"))));
        assertTrue(participantsUnchanged);
        assertTrue(auditUnchanged);
    }

    @Test
    void bracketGameCreationRecoversPersistedGameWhenMatchStillLooksScheduled() {
        var event = closedRoundWithQualifiers("bracket-game-recover", 2, 2);
        TournamentBracketMatch scheduled = service.createRoundTwoBracket(event.id(), event.organizerToken())
                .matches().get(0);
        Tournament tournament = repository.transact(event.id(), TournamentRepository.Transaction::tournament).orElseThrow();
        TournamentRegistration first = repository.transact(event.id(), tx -> tx.registrationById(
                scheduled.participantARegistrationId()).orElseThrow());
        TournamentRegistration second = repository.transact(event.id(), tx -> tx.registrationById(
                scheduled.participantBRegistrationId()).orElseThrow());
        GameState persistedInitial = TournamentGameFactory.create(tournament.rules(), first.displayName(), second.displayName(),
                scheduled.createdAt());
        String publicGameId = java.util.UUID.randomUUID().toString();
        persistedInitial.id = publicGameId;
        games.createOrGetTournamentBracketGame(java.util.UUID.fromString(scheduled.id()), persistedInitial);

        BracketGameStarted recovered = service.createOrRecoverBracketGame(event.id(), 2, scheduled.id(),
                event.organizerToken());
        assertTrue(recovered.replayed());
        assertEquals(publicGameId, recovered.publicGameId());
        assertEquals(TournamentBracketMatch.Status.ACTIVE, repository.transact(event.id(), tx ->
                tx.bracketMatch(2, scheduled.id()).orElseThrow().status()));

        GameState wrongParticipantSnapshot = TournamentGameFactory.create(tournament.rules(),
                first.displayName() + " 변경", second.displayName(), scheduled.createdAt());
        wrongParticipantSnapshot.id = publicGameId;
        assertThrows(IllegalStateException.class, () -> games.createOrGetTournamentBracketGame(
                java.util.UUID.fromString(scheduled.id()), wrongParticipantSnapshot));

        var changedRules = new TournamentRules(tournament.rules().piecesPerTeam(),
                !tournament.rules().backDoEnabled(), tournament.rules().noPiecesPolicy(),
                tournament.rules().startBackDoPolicy(), tournament.rules().determineTeamOrder());
        GameState wrongRulesSnapshot = TournamentGameFactory.create(changedRules,
                first.displayName(), second.displayName(), scheduled.createdAt());
        wrongRulesSnapshot.id = publicGameId;
        assertThrows(IllegalStateException.class, () -> games.createOrGetTournamentBracketGame(
                java.util.UUID.fromString(scheduled.id()), wrongRulesSnapshot));
    }

    @Test
    void bracketGameCreationRequiresManagerAndRejectsByeOrCancelledMatch() {
        var event = closedRoundWithQualifiers("bracket-game-reject-bye", 3, 3);
        var bracket = service.createRoundTwoBracket(event.id(), event.organizerToken());
        TournamentBracketMatch bye = bracket.matches().stream()
                .filter(match -> match.status() == TournamentBracketMatch.Status.BYE).findFirst().orElseThrow();
        TournamentBracketMatch scheduled = bracket.matches().stream()
                .filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED).findFirst().orElseThrow();
        assertCode(FORBIDDEN, () -> service.createOrRecoverBracketGame(event.id(), 2, scheduled.id(), "wrong-manager"));
        assertCode(INVALID_TRANSITION, () -> service.createOrRecoverBracketGame(event.id(), 2, bye.id(),
                event.organizerToken()));

        repository.transact(event.id(), tx -> {
            TournamentBracketMatch cancelled = new TournamentBracketMatch(scheduled.id(), scheduled.tournamentId(),
                    scheduled.roundNo(), scheduled.matchOrder(), scheduled.participantARegistrationId(),
                    scheduled.participantBRegistrationId(), TournamentBracketMatch.Status.CANCELLED, null, null,
                    null, null, null, null, null, scheduled.createdAt(), scheduled.version() + 1);
            tx.saveBracketMatch(cancelled);
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createOrRecoverBracketGame(event.id(), 2, scheduled.id(),
                event.organizerToken()));
    }

    @Test
    void roundOneFinalizationStoresZeroOrOneQualifierResultAndReplaysExactlyOnce() {
        for (int qualifiedCount : List.of(0, 1)) {
            var event = closedRoundWithQualifiers("round-one-finalize-" + qualifiedCount,
                    2, qualifiedCount);
            TournamentFinalized result = service.finalizeRoundOne(event.id(), event.organizerToken());
            assertEquals(TournamentStatus.COMPLETED, result.status());
            assertFalse(result.replayed());
            String expectedChampion = repository.transact(event.id(), tx -> tx.roundParticipants(1).stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.QUALIFIED)
                    .map(TournamentRoundParticipant::registrationId).findFirst().orElse(null));
            assertEquals(expectedChampion, result.championRegistrationId());
            assertEquals(TournamentStatus.COMPLETED, service.publicTournament(event.id()).status());

            TournamentFinalized replay = service.finalizeRoundOne(event.id(), event.organizerToken());
            assertEquals(TournamentStatus.COMPLETED, replay.status());
            assertTrue(replay.replayed());
            assertEquals(result.championRegistrationId(), replay.championRegistrationId());
            long completionEvents = repository.transact(event.id(), tx -> tx.tournamentEvents().stream()
                    .filter(e -> e.action().equals("TOURNAMENT_COMPLETED")).count());
            assertEquals(1L, completionEvents);
        }
    }

    @Test
    void roundOneFinalizationRequiresManagerClosedRoundAndEligibleTournament() {
        var active = startRoundWithThree("finalize-open-round");
        assertCode(INVALID_TRANSITION, () -> service.finalizeRoundOne(active.id(), active.organizerToken()));
        assertCode(FORBIDDEN, () -> service.finalizeRoundOne(active.id(), "wrong-manager"));

        var cancelled = closedRoundWithQualifiers("finalize-cancelled", 2, 0);
        service.cancel(cancelled.id(), cancelled.organizerToken(), "cancelled");
        assertCode(INVALID_TRANSITION, () -> service.finalizeRoundOne(cancelled.id(), cancelled.organizerToken()));

        var ineligible = closedRoundWithQualifiers("finalize-too-many", 3, 2);
        assertCode(INVALID_TRANSITION,
                () -> service.finalizeRoundOne(ineligible.id(), ineligible.organizerToken()));
        assertEquals(TournamentStatus.REGISTRATION_CLOSED, service.publicTournament(ineligible.id()).status());
    }

    @Test
    void completedTournamentRejectsNewApplicationsAndRejectedParticipantReapplications() {
        var event = create(3, ApprovalMode.ORGANIZER);
        var rejected = service.apply(event.id(), "Rejected", key("finalize-rejected"));
        var qualified = service.apply(event.id(), "Qualified one", key("finalize-qualified-one"));
        var eliminated = service.apply(event.id(), "Eliminated one", key("finalize-eliminated-one"));
        service.reject(event.id(), rejected.registrationId(), event.organizerToken(), "Not eligible");
        service.approve(event.id(), qualified.registrationId(), event.organizerToken());
        service.approve(event.id(), eliminated.registrationId(), event.organizerToken());
        service.closeRegistration(event.id(), event.organizerToken());
        service.startRoundOne(event.id(), 1, Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken());

        Instant now = Instant.parse("2026-12-03T03:30:00Z");
        repository.transact(event.id(), tx -> {
            List<TournamentRoundParticipant> participants = tx.roundParticipants(1);
            for (int i = 0; i < participants.size(); i++) {
                TournamentRoundParticipant participant = participants.get(i);
                boolean qualifies = i == 0;
                tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), 1,
                        participant.registrationId(), qualifies ? 3 : 0,
                        qualifies ? TournamentRoundParticipant.Status.QUALIFIED
                                : TournamentRoundParticipant.Status.ELIMINATED,
                        participant.createdAt(), participant.version() + 1));
            }
            TournamentRound round = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(event.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), now.minusSeconds(60), now, round.version() + 1));
            return null;
        });

        service.finalizeRoundOne(event.id(), event.organizerToken());

        assertCode(INVALID_TRANSITION, () -> service.apply(event.id(), "Late", key("finalize-late-application")));
        assertCode(INVALID_TRANSITION, () -> service.reapply(event.id(), rejected.participantToken(),
                "Late reapplication", key("finalize-late-reapplication")));
        assertEquals(3, service.organizerRegistrations(event.id(), event.organizerToken()).size());
    }

    @Test
    void roundTwoBracketGenerationRequiresClosedRoundManagerAndSupportedQualifierCount() {
        var active = startRoundWithThree("bracket-active-round");
        assertCode(INVALID_TRANSITION, () -> service.createRoundTwoBracket(active.id(), active.organizerToken()));
        assertCode(FORBIDDEN, () -> service.createRoundTwoBracket(active.id(), "wrong-manager"));

        for (int qualifiedCount : List.of(0, 1)) {
            int participantCount = Math.max(2, qualifiedCount);
            var event = closedRoundWithQualifiers("bracket-unsupported-" + qualifiedCount,
                    participantCount, qualifiedCount);
            assertCode(INVALID_REQUEST, () -> service.createRoundTwoBracket(event.id(), event.organizerToken()));
            boolean absentRound = repository.transact(event.id(), tx -> Boolean.valueOf(tx.round(2).isEmpty()));
            assertTrue(absentRound);
        }

        var cancelled = closedRoundWithQualifiers("bracket-cancelled", 2, 2);
        service.cancel(cancelled.id(), cancelled.organizerToken(), "Cancelled before bracket generation");
        assertCode(INVALID_TRANSITION,
                () -> service.createRoundTwoBracket(cancelled.id(), cancelled.organizerToken()));

        var cancelledAfterBracket = closedRoundWithQualifiers("bracket-cancelled-after-create", 2, 2);
        service.createRoundTwoBracket(cancelledAfterBracket.id(), cancelledAfterBracket.organizerToken());
        repository.transact(cancelledAfterBracket.id(), tx -> {
            Tournament current = tx.tournament().orElseThrow();
            tx.saveTournament(current.withState(TournamentStatus.CANCELLED, false));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createRoundTwoBracket(cancelledAfterBracket.id(),
                cancelledAfterBracket.organizerToken()));
    }

    @Test
    void roundTwoBracketGenerationRollsBackRoundParticipantsAndPartialMatches() {
        var event = closedRoundWithQualifiers("bracket-rollback", 4, 4);
        java.util.concurrent.atomic.AtomicInteger savedMatches = new java.util.concurrent.atomic.AtomicInteger();
        TournamentRepository failingRepository = new TournamentRepository() {
            @Override public <T> T transact(String tournamentId,
                                            java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(tournamentId, tx -> {
                    TournamentRepository.Transaction failing = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                            TournamentRepository.Transaction.class.getClassLoader(),
                            new Class<?>[]{TournamentRepository.Transaction.class}, (proxy, method, args) -> {
                                if (method.getName().equals("saveBracketMatch")
                                        && savedMatches.incrementAndGet() == 2)
                                    throw new IllegalStateException("second bracket match failed");
                                try {
                                    return method.invoke(tx, args);
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
                    return work.apply(failing);
                });
            }
        };
        TournamentService failingService = new TournamentService(failingRepository, games,
                new java.security.SecureRandom(), Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));

        assertThrows(IllegalStateException.class,
                () -> failingService.createRoundTwoBracket(event.id(), event.organizerToken()));
        boolean absentRound = repository.transact(event.id(), tx -> Boolean.valueOf(tx.round(2).isEmpty()));
        boolean absentParticipants = repository.transact(event.id(),
                tx -> Boolean.valueOf(tx.roundParticipants(2).isEmpty()));
        boolean absentMatches = repository.transact(event.id(), tx -> Boolean.valueOf(tx.bracketMatches(2).isEmpty()));
        assertTrue(absentRound);
        assertTrue(absentParticipants);
        assertTrue(absentMatches);
    }

    @Test
    void waitingPoolIdentifiesCallerAndExposesOnlyEligibleConfirmedRoundParticipants() {
        var event = startRoundWithThree("pool");
        String first = key("pool-1"), second = key("pool-2"), third = key("pool-3");
        var own = service.waitingPool(event.id(), first);
        assertEquals("Player 1", own.me().displayName());
        assertEquals(2, own.opponents().size());
        assertFalse(own.toString().contains(first));
        assertCode(FORBIDDEN, () -> service.waitingPool(event.id(), key("unknown-pool")));
    }

    @Test
    void challengeLocksBothParticipantsAndOnlyRecipientCanAccept() {
        var event = startRoundWithThree("lock");
        String first = key("lock-1"), second = key("lock-2"), third = key("lock-3");
        var ids = registrations(event.id());
        var challenge = service.createChallenge(event.id(), first, ids.get(1));
        assertEquals(TournamentChallenge.Status.PENDING, challenge.status());
        assertEquals(600, java.time.Duration.between(challenge.createdAt(), challenge.expiresAt()).toSeconds());
        var recipientView = service.waitingPool(event.id(), second);
        assertEquals(1, recipientView.incomingChallenges().size());
        assertEquals(challenge.challengeId(), recipientView.incomingChallenges().get(0).challengeId());
        assertEquals(ids.get(0), recipientView.incomingChallenges().get(0).otherParticipantRegistrationId());
        assertEquals("Player 1", recipientView.incomingChallenges().get(0).otherParticipantName());
        assertTrue(recipientView.opponents().isEmpty());
        assertEquals(ParticipantActivityState.CHALLENGE_PENDING, recipientView.me().activityState());
        var requesterView = service.waitingPool(event.id(), first);
        assertEquals(TournamentRoundParticipant.Status.WAITING, requesterView.me().state());
        assertEquals(ParticipantActivityState.CHALLENGE_PENDING, requesterView.me().activityState());
        assertEquals(challenge.challengeId(), requesterView.outgoingChallenges().get(0).challengeId());
        assertEquals(TournamentChallenge.Status.PENDING, requesterView.outgoingChallenges().get(0).status());
        assertEquals(challenge.expiresAt(), requesterView.outgoingChallenges().get(0).expiresAt());
        assertEquals(1, service.roundOneStandings(event.id(), event.organizerToken()).activeChallengeCount());
        assertTrue(service.roundOneStandings(event.id(), event.organizerToken()).participants().stream()
                .filter(p -> p.registrationId().equals(ids.get(0)) || p.registrationId().equals(ids.get(1)))
                .allMatch(p -> p.activityState() == ParticipantActivityState.CHALLENGE_PENDING));
        assertEquals(0, service.waitingPool(event.id(), third).opponents().size());
        assertTrue(service.waitingPool(event.id(), third).incomingChallenges().isEmpty());
        assertTrue(service.waitingPool(event.id(), third).outgoingChallenges().isEmpty());
        assertTrue(service.waitingPool(event.id(), third).activeChallenges().isEmpty());
        assertTrue(service.waitingPool(event.id(), first).opponents().isEmpty());
        assertCode(INVALID_TRANSITION, () -> service.createChallenge(event.id(), second, ids.get(2)));
        assertCode(FORBIDDEN, () -> service.acceptChallenge(event.id(), challenge.challengeId(), first));
        String visibleChallengeId = recipientView.incomingChallenges().get(0).challengeId();
        var accepted = service.acceptChallenge(event.id(), visibleChallengeId, second);
        assertEquals(TournamentChallenge.Status.ACTIVE, accepted.status());
        assertNotNull(accepted.publicGameId());
        assertEquals(TournamentChallenge.Status.ACTIVE,
                service.acceptChallenge(event.id(), challenge.challengeId(), second).status());
        assertEquals(accepted.publicGameId(), service.acceptChallenge(event.id(), challenge.challengeId(), second).publicGameId());
        var game = games.findById(accepted.publicGameId());
        assertEquals(List.of("Player 1"), game.teams.get(0).participants);
        assertEquals(List.of("Player 2"), game.teams.get(1).participants);
        assertEquals(4, game.piecesPerTeam);
        assertFalse(game.backDoEnabled);
        assertTrue(game.determiningTeamOrder);
        var requesterActive = service.waitingPool(event.id(), first);
        var recipientActive = service.waitingPool(event.id(), second);
        assertEquals(challenge.challengeId(), requesterActive.activeChallenges().get(0).challengeId());
        assertEquals(challenge.challengeId(), recipientActive.activeChallenges().get(0).challengeId());
        assertEquals(TournamentRoundParticipant.Status.WAITING, requesterActive.me().state());
        assertEquals(ParticipantActivityState.MATCH_ACTIVE, requesterActive.me().activityState());
        assertEquals(ParticipantActivityState.MATCH_ACTIVE, recipientActive.me().activityState());
        assertTrue(service.waitingPool(event.id(), first).outgoingChallenges().isEmpty());
        assertEquals(1, service.roundOneStandings(event.id(), event.organizerToken()).activeChallengeCount());
        var standings = service.roundOneStandings(event.id(), event.organizerToken());
        assertTrue(standings.participants().stream().filter(p -> p.registrationId().equals(ids.get(0))
                || p.registrationId().equals(ids.get(1))).allMatch(p ->
                p.activityState() == ParticipantActivityState.MATCH_ACTIVE
                        && p.state() == TournamentRoundParticipant.Status.WAITING));
        assertCode(INVALID_TRANSITION, () -> service.createChallenge(event.id(), third, ids.get(0)));
    }

    @Test
    void waitingPoolRecoversAcceptedGameAfterGameCommitAndAcceptRetryIsIdempotent() {
        var event = startRoundWithThree("orchestration-recovery");
        String challenger = key("orchestration-recovery-1"), recipient = key("orchestration-recovery-2");
        var challenge = service.createChallenge(event.id(), challenger, registrations(event.id()).get(1));
        var flakyGames = new InMemoryGameRepository() {
            private boolean failAfterCreate = true;
            @Override public synchronized TournamentGame createOrGetTournamentGame(
                    java.util.UUID challengeId, GameState requestedGame) {
                TournamentGame game = super.createOrGetTournamentGame(challengeId, requestedGame);
                if (failAfterCreate) {
                    failAfterCreate = false;
                    throw new IllegalStateException("simulated process loss after game commit");
                }
                return game;
            }
        };
        var recoveringService = new TournamentService(repository, flakyGames, new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));

        assertThrows(IllegalStateException.class,
                () -> recoveringService.acceptChallenge(event.id(), challenge.challengeId(), recipient));
        assertEquals(TournamentChallenge.Status.ACCEPTED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
        var durableGame = flakyGames.findTournamentGameByChallengeId(java.util.UUID.fromString(challenge.challengeId()));
        assertNotNull(durableGame);

        TournamentRound activeRound = repository.transact(event.id(), tx -> tx.round(1).orElseThrow());
        repository.transact(event.id(), tx -> {
            tx.saveRound(new TournamentRound(activeRound.tournamentId(), activeRound.roundNo(), activeRound.type(),
                    TournamentRound.Status.CLOSING, activeRound.targetQualifiers(), activeRound.deadlineAt(),
                    activeRound.startedAt(), null, activeRound.version() + 1));
            return null;
        });

        var pool = recoveringService.waitingPool(event.id(), challenger);
        var active = pool.activeChallenges().get(0);
        assertEquals(TournamentChallenge.Status.ACTIVE, active.status());
        assertEquals(durableGame.identity().publicGameId(), active.publicGameId());
        assertEquals(active.publicGameId(), recoveringService.acceptChallenge(
                event.id(), challenge.challengeId(), recipient).publicGameId());
        GameState game = flakyGames.findById(active.publicGameId());
        assertEquals("Player 1", game.teams.get(0).participants.get(0));
        assertEquals("Player 2", game.teams.get(1).participants.get(0));
        assertEquals(4, game.piecesPerTeam);
        assertFalse(game.backDoEnabled);
        assertEquals(BoardEngine.NoPiecesPolicy.PLACE_FIRST, game.noPiecesPolicy);
        assertEquals(BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, game.startBackDoPolicy);
        assertTrue(game.determineTeamOrderOnStart);
        assertTrue(game.determiningTeamOrder);
    }

    @Test
    void acceptedGameCreationRunsInsideTheTournamentActivationTransaction() {
        var event = startRoundWithThree("activation-transaction-boundary");
        String challenger = key("activation-transaction-boundary-1");
        String recipient = key("activation-transaction-boundary-2");
        var challenge = service.createChallenge(event.id(), challenger, registrations(event.id()).get(1));
        var inTransaction = ThreadLocal.withInitial(() -> false);
        TournamentRepository observingRepository = new TournamentRepository() {
            @Override public <T> T transact(String tournamentId,
                                            java.util.function.Function<TournamentRepository.Transaction, T> work) {
                return repository.transact(tournamentId, tx -> {
                    inTransaction.set(true);
                    try {
                        TournamentRepository.Transaction observed = (TournamentRepository.Transaction) Proxy.newProxyInstance(
                                TournamentRepository.Transaction.class.getClassLoader(),
                                new Class<?>[]{TournamentRepository.Transaction.class},
                                (proxy, method, args) -> {
                                    try {
                                        return method.invoke(tx, args);
                                    } catch (InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
                        return work.apply(observed);
                    } finally {
                        inTransaction.remove();
                    }
                });
            }
        };
        InMemoryGameRepository observingGames = new InMemoryGameRepository() {
            @Override public synchronized TournamentGame createOrGetTournamentGame(
                    java.util.UUID challengeId, GameState requestedGame) {
                assertTrue(inTransaction.get(), "game creation and mapping must join the activation transaction");
                return super.createOrGetTournamentGame(challengeId, requestedGame);
            }
        };
        TournamentService transactionalService = new TournamentService(observingRepository, observingGames,
                new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));

        var activated = transactionalService.acceptChallenge(event.id(), challenge.challengeId(), recipient);

        assertEquals(TournamentChallenge.Status.ACTIVE, activated.status());
        assertNotNull(activated.publicGameId());
        assertEquals(1, repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents).stream()
                .filter(entry -> entry.action().equals("CHALLENGE_ACTIVE")
                        && entry.entityId().equals(challenge.challengeId())).count());
    }

    @Test
    void closedRoundDoesNotActivateAnAcceptedChallengeAfterGameCreationFailure() {
        var event = startRoundWithThree("closed-recovery");
        String challenger = key("closed-recovery-1"), recipient = key("closed-recovery-2");
        var challenge = service.createChallenge(event.id(), challenger, registrations(event.id()).get(1));
        int[] createCalls = {0};
        var failingGames = new InMemoryGameRepository() {
            @Override public synchronized TournamentGame createOrGetTournamentGame(
                    java.util.UUID challengeId, GameState requestedGame) {
                createCalls[0]++;
                throw new IllegalStateException("simulated game store failure");
            }
        };
        var recoveringService = new TournamentService(repository, failingGames, new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));

        assertThrows(IllegalStateException.class,
                () -> recoveringService.acceptChallenge(event.id(), challenge.challengeId(), recipient));
        assertEquals(TournamentChallenge.Status.ACCEPTED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
        TournamentRound activeRound = repository.transact(event.id(), tx -> tx.round(1).orElseThrow());
        repository.transact(event.id(), tx -> {
            tx.saveRound(new TournamentRound(activeRound.tournamentId(), activeRound.roundNo(), activeRound.type(),
                    TournamentRound.Status.CLOSED, activeRound.targetQualifiers(), activeRound.deadlineAt(),
                    activeRound.startedAt(), Instant.parse("2026-12-03T03:01:00Z"), activeRound.version() + 1));
            return null;
        });

        assertCode(INVALID_TRANSITION,
                () -> recoveringService.acceptChallenge(event.id(), challenge.challengeId(), recipient));
        assertEquals(1, createCalls[0], "a closed round must not create a late game on accept retry");
        assertEquals(TournamentChallenge.Status.ACCEPTED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
        assertEquals(null, failingGames.findTournamentGameByChallengeId(
                java.util.UUID.fromString(challenge.challengeId())));
    }

    @Test
    void forceCloseDrainsDurablyAcceptedChallengeWhoseGameCreationFailed() {
        var event = startRoundWithThree("force-close-accepted-recovery");
        List<String> ids = registrations(event.id());
        String challenger = key("force-close-accepted-recovery-1");
        String recipient = key("force-close-accepted-recovery-2");
        var challenge = service.createChallenge(event.id(), challenger, ids.get(1));
        boolean[] failBeforeCreate = {true};
        var recoveringGames = new InMemoryGameRepository() {
            @Override public synchronized TournamentGame createOrGetTournamentGame(
                    java.util.UUID challengeId, GameState requestedGame) {
                if (failBeforeCreate[0]) {
                    failBeforeCreate[0] = false;
                    throw new IllegalStateException("simulated game store unavailable before creation");
                }
                return super.createOrGetTournamentGame(challengeId, requestedGame);
            }
        };
        games = recoveringGames;
        var failingService = new TournamentService(repository, recoveringGames,
                new java.security.SecureRandom(), Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));
        TournamentRound initialRound = repository.transact(event.id(), tx -> tx.round(1).orElseThrow());
        Instant deadline = Instant.parse("2026-12-03T03:05:00Z");
        repository.transact(event.id(), tx -> {
            tx.saveRound(new TournamentRound(initialRound.tournamentId(), initialRound.roundNo(), initialRound.type(),
                    initialRound.status(), initialRound.targetQualifiers(), deadline, initialRound.startedAt(),
                    initialRound.endedAt(), initialRound.version() + 1));
            return null;
        });

        assertThrows(IllegalStateException.class,
                () -> failingService.acceptChallenge(event.id(), challenge.challengeId(), recipient));
        assertEquals(TournamentChallenge.Status.ACCEPTED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
        assertNull(recoveringGames.findTournamentGameByChallengeId(java.util.UUID.fromString(challenge.challengeId())));

        var recoveringService = new TournamentService(repository, recoveringGames, new java.security.SecureRandom(),
                Clock.fixed(deadline.plusSeconds(60), ZoneOffset.UTC));
        assertEquals(TournamentRound.Status.CLOSING,
                recoveringService.closeRoundOne(event.id(), event.organizerToken()).status());
        assertEquals(TournamentChallenge.Status.ACCEPTED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));

        var pool = recoveringService.waitingPool(event.id(), challenger);
        var active = pool.activeChallenges().stream()
                .filter(item -> item.challengeId().equals(challenge.challengeId())).findFirst().orElseThrow();
        assertEquals(TournamentChallenge.Status.ACTIVE, active.status());
        assertNotNull(active.publicGameId());
        assertEquals(TournamentRound.Status.CLOSING,
                repository.transact(event.id(), tx -> tx.round(1).orElseThrow().status()));

        finishTournamentGame(active.publicGameId(), 1, 2);
        TournamentMatchGame result = recoveringService.consumeChallengeResult(event.id(), challenge.challengeId(), challenger);
        assertEquals(ids.get(0), result.winnerRegistrationId());
        assertEquals(TournamentRound.Status.CLOSED,
                repository.transact(event.id(), tx -> tx.round(1).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(event.id(), tx ->
                tx.roundParticipant(1, ids.get(0)).orElseThrow().status()));
        assertEquals(Integer.valueOf(1), repository.transact(event.id(), tx ->
                tx.roundParticipant(1, ids.get(0)).orElseThrow().wins()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(event.id(), tx ->
                tx.roundParticipant(1, ids.get(1)).orElseThrow().status()));
        assertEquals(Integer.valueOf(0), repository.transact(event.id(), tx ->
                tx.roundParticipant(1, ids.get(1)).orElseThrow().wins()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(event.id(), tx ->
                tx.roundParticipant(1, ids.get(2)).orElseThrow().status()));
    }

    @Test
    void managerCanCloseAtExactDeadlineInstant() {
        var event = create(3, ApprovalMode.IMMEDIATE);
        service.apply(event.id(), "Player 1", key("deadline-equality-1"));
        service.apply(event.id(), "Player 2", key("deadline-equality-2"));
        service.closeRegistration(event.id(), event.organizerToken());
        Instant deadline = Instant.parse("2026-12-03T03:05:00Z");
        service.startRoundOne(event.id(), 1, deadline, event.organizerToken());

        service = new TournamentService(repository, games, new java.security.SecureRandom(),
                Clock.fixed(deadline, ZoneOffset.UTC));
        TournamentRound closed = service.closeRoundOne(event.id(), event.organizerToken());

        assertEquals(TournamentRound.Status.CLOSED, closed.status());
        assertEquals(deadline, closed.endedAt());
        boolean allEliminated = repository.transact(event.id(), tx -> tx.roundParticipants(1).stream()
                .allMatch(p -> p.status() == TournamentRoundParticipant.Status.ELIMINATED));
        assertTrue(allEliminated);
    }

    @Test
    void declineAndRequesterCancelReleaseParticipantsAndWrongActorsAreRejected() {
        var event = startRoundWithThree("release");
        String first = key("release-1"), second = key("release-2"), third = key("release-3");
        var ids = registrations(event.id());
        var declined = service.createChallenge(event.id(), first, ids.get(1));
        assertCode(FORBIDDEN, () -> service.cancelChallenge(event.id(), declined.challengeId(), second));
        assertEquals(TournamentChallenge.Status.DECLINED,
                service.declineChallenge(event.id(), declined.challengeId(), second).status());
        assertEquals(2, service.waitingPool(event.id(), first).opponents().size());
        assertTrue(service.waitingPool(event.id(), first).outgoingChallenges().isEmpty());
        assertTrue(service.waitingPool(event.id(), second).incomingChallenges().isEmpty());
        assertEquals(ParticipantActivityState.WAITING, service.waitingPool(event.id(), first).me().activityState());
        assertEquals(ParticipantActivityState.WAITING, service.waitingPool(event.id(), second).me().activityState());
        var cancelled = service.createChallenge(event.id(), third, ids.get(0));
        assertCode(FORBIDDEN, () -> service.cancelChallenge(event.id(), cancelled.challengeId(), second));
        assertEquals(TournamentChallenge.Status.CANCELLED,
                service.cancelChallenge(event.id(), cancelled.challengeId(), third).status());
        assertEquals(TournamentChallenge.Status.CANCELLED,
                service.cancelChallenge(event.id(), cancelled.challengeId(), third).status());
        assertTrue(service.waitingPool(event.id(), third).outgoingChallenges().isEmpty());
        assertTrue(service.waitingPool(event.id(), first).incomingChallenges().isEmpty());
        assertEquals(ParticipantActivityState.WAITING, service.waitingPool(event.id(), third).me().activityState());
        assertEquals(ParticipantActivityState.WAITING, service.waitingPool(event.id(), first).me().activityState());
    }

    @Test
    void acceptanceAtExpiryPersistsExpiryBeforeReturningConflictAndReleasesBoth() {
        var event = startRoundWithThree("expiry");
        String first = key("expiry-1"), second = key("expiry-2"), third = key("expiry-3");
        var ids = registrations(event.id());
        var challenge = service.createChallenge(event.id(), first, ids.get(1));
        service = new TournamentService(repository, new java.security.SecureRandom(),
                Clock.fixed(challenge.expiresAt(), ZoneOffset.UTC));
        assertCode(CHALLENGE_EXPIRED, () -> service.acceptChallenge(event.id(), challenge.challengeId(), second));
        assertEquals(TournamentChallenge.Status.EXPIRED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
        assertEquals(2, service.waitingPool(event.id(), third).opponents().size());
        assertEquals(2, service.waitingPool(event.id(), first).opponents().size());
        assertTrue(service.waitingPool(event.id(), first).outgoingChallenges().isEmpty());
        assertTrue(service.waitingPool(event.id(), second).incomingChallenges().isEmpty());
        assertEquals(ParticipantActivityState.WAITING, service.waitingPool(event.id(), first).me().activityState());
        assertEquals(ParticipantActivityState.WAITING, service.waitingPool(event.id(), second).me().activityState());
    }

    @Test
    void managerStandingsExpiresPendingChallengesWithoutChangingActiveOrClosingRoundState() {
        for (TournamentRound.Status roundStatus : List.of(TournamentRound.Status.ACTIVE,
                TournamentRound.Status.CLOSING)) {
            var event = startRoundWithThree("manager-expiry-" + roundStatus);
            String first = key("manager-expiry-" + roundStatus + "-1");
            var ids = registrations(event.id());
            var challenge = service.createChallenge(event.id(), first, ids.get(1));
            if (roundStatus == TournamentRound.Status.CLOSING) {
                TournamentRound active = repository.transact(event.id(), tx -> tx.round(1).orElseThrow());
                repository.transact(event.id(), tx -> {
                    tx.saveRound(new TournamentRound(active.tournamentId(), active.roundNo(), active.type(),
                            TournamentRound.Status.CLOSING, active.targetQualifiers(), active.deadlineAt(),
                            active.startedAt(), null, active.version() + 1));
                    return null;
                });
            }
            service = new TournamentService(repository, new java.security.SecureRandom(),
                    Clock.fixed(challenge.expiresAt(), ZoneOffset.UTC));

            Standings standings = service.roundOneStandings(event.id(), event.organizerToken());

            assertEquals(TournamentChallenge.Status.EXPIRED, repository.transact(event.id(), tx ->
                    tx.challenge(challenge.challengeId()).orElseThrow().status()));
            assertEquals(0, standings.activeChallengeCount());
            assertTrue(standings.participants().stream()
                    .filter(p -> p.registrationId().equals(ids.get(0)) || p.registrationId().equals(ids.get(1)))
                    .allMatch(p -> p.activityState() == ParticipantActivityState.WAITING));
            assertEquals(roundStatus, repository.transact(event.id(), tx -> tx.round(1).orElseThrow().status()));
            assertTrue(repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents).stream()
                    .anyMatch(e -> e.action().equals("CHALLENGE_EXPIRED")
                            && e.entityId().equals(challenge.challengeId())));

            // Restore the fixture clock for creating the next independent scenario.
            service = new TournamentService(repository, new java.security.SecureRandom(),
                    Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));
        }
    }

    @Test
    void closingRoundBlocksPoolAndNewChallengesAndStandingsAreManagerOnly() {
        var event = startRoundWithThree("closing");
        String first = key("closing-1");
        var ids = registrations(event.id());
        TournamentRound active = repository.transact(event.id(), tx -> tx.round(1).orElseThrow());
        repository.transact(event.id(), tx -> {
            tx.saveRound(new TournamentRound(active.tournamentId(), active.roundNo(), active.type(),
                    TournamentRound.Status.CLOSING, active.targetQualifiers(), active.deadlineAt(),
                    active.startedAt(), null, active.version() + 1));
            return null;
        });
        assertCode(INVALID_TRANSITION, () -> service.createChallenge(event.id(), first, ids.get(1)));
        assertCode(INVALID_TRANSITION, () -> service.waitingPool(event.id(), first));
        assertCode(FORBIDDEN, () -> service.roundOneStandings(event.id(), "wrong"));
        assertEquals(3, service.roundOneStandings(event.id(), event.organizerToken()).participants().size());
    }

    @Test
    void consumesServerRankResultMapsTeamsAndIsIdempotentAcrossServiceRestart() {
        var event = startRoundWithThree("result-basic");
        var ids = registrations(event.id());
        String challenger = key("result-basic-1"), challenged = key("result-basic-2");
        var challenge = service.createChallenge(event.id(), challenger, ids.get(1));
        var active = service.acceptChallenge(event.id(), challenge.challengeId(), challenged);
        finishTournamentGame(active.publicGameId(), 2, 1); // T2 is the winner.

        TournamentMatchGame consumed = service.consumeChallengeResult(event.id(), challenge.challengeId(), challenger);
        assertEquals(ids.get(1), consumed.winnerRegistrationId());
        assertEquals(ids.get(0), consumed.loserRegistrationId());
        assertEquals(TournamentChallenge.Status.COMPLETED, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
        assertEquals(Integer.valueOf(1), repository.transact(event.id(), tx -> tx.roundParticipant(1, ids.get(1)).orElseThrow().wins()));
        assertEquals(Integer.valueOf(0), repository.transact(event.id(), tx -> tx.roundParticipant(1, ids.get(0)).orElseThrow().wins()));

        service = new TournamentService(repository, games, new java.security.SecureRandom(),
                Clock.fixed(Instant.parse("2026-12-03T03:00:00Z"), ZoneOffset.UTC));
        assertEquals(consumed, service.consumeChallengeResult(event.id(), challenge.challengeId(), challenged));
        assertEquals(Integer.valueOf(1), repository.transact(event.id(), tx -> tx.roundParticipant(1, ids.get(1)).orElseThrow().wins()));
    }

    @Test
    void thirdWinAtomicallyClosesRoundCancelsPendingAndRetainsAlreadyActiveChallenge() {
        var event = create(6, ApprovalMode.IMMEDIATE);
        List<String> capabilities = List.of(key("threshold-1"), key("threshold-2"), key("threshold-3"),
                key("threshold-4"), key("threshold-5"), key("threshold-6"));
        for (int i = 0; i < capabilities.size(); i++) service.apply(event.id(), "Player " + (i + 1), capabilities.get(i));
        service.startRoundOne(event.id(), 1, Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken());
        List<String> ids = registrations(event.id());
        var draining = service.createChallenge(event.id(), capabilities.get(4), ids.get(5));
        var alreadyActive = service.createChallenge(event.id(), capabilities.get(2), ids.get(3));
        service.acceptChallenge(event.id(), alreadyActive.challengeId(), capabilities.get(3));

        TournamentMatchGame thirdResult = null;
        for (int win = 1; win <= 3; win++) {
            var challenge = service.createChallenge(event.id(), capabilities.get(0), ids.get(1));
            var active = service.acceptChallenge(event.id(), challenge.challengeId(), capabilities.get(1));
            finishTournamentGame(active.publicGameId(), 1, 2);
            thirdResult = service.consumeChallengeResult(event.id(), challenge.challengeId(), capabilities.get(0));
        }

        assertNotNull(thirdResult);
        assertEquals(TournamentRound.Status.CLOSING, repository.transact(event.id(), tx -> tx.round(1).orElseThrow().status()));
        assertEquals(TournamentChallenge.Status.CANCELLED_BY_ROUND_CLOSE, repository.transact(event.id(), tx ->
                tx.challenge(draining.challengeId()).orElseThrow().status()));
        assertEquals(TournamentChallenge.Status.ACTIVE, repository.transact(event.id(), tx ->
                tx.challenge(alreadyActive.challengeId()).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.QUALIFIED, repository.transact(event.id(), tx ->
                tx.roundParticipant(1, ids.get(0)).orElseThrow().status()));
        assertTrue(repository.transact(event.id(), TournamentRepository.Transaction::tournamentEvents).stream()
                .anyMatch(e -> e.action().equals("ROUND_CLOSING")));
    }

    @Test
    void rejectsNonParticipantAndInvalidOrAmbiguousFinishedSnapshots() {
        var event = startRoundWithThree("result-invalid");
        var ids = registrations(event.id());
        var challenge = service.createChallenge(event.id(), key("result-invalid-1"), ids.get(1));
        var active = service.acceptChallenge(event.id(), challenge.challengeId(), key("result-invalid-2"));
        finishTournamentGame(active.publicGameId(), 1, 2);
        assertCode(FORBIDDEN, () -> service.consumeChallengeResult(event.id(), challenge.challengeId(), key("result-invalid-3")));

        GameState game = games.findById(active.publicGameId());
        game.teams.get(1).rank = 1;
        games.save(game); // Duplicate ranks are not an authoritative final result.
        assertCode(INVALID_TRANSITION, () -> service.consumeChallengeResult(event.id(), challenge.challengeId(), key("result-invalid-1")));
        assertEquals(Integer.valueOf(0), repository.transact(event.id(), tx -> tx.roundParticipant(1, ids.get(0)).orElseThrow().wins()));
        assertEquals(TournamentChallenge.Status.ACTIVE, repository.transact(event.id(), tx ->
                tx.challenge(challenge.challengeId()).orElseThrow().status()));
    }

    @Test
    void rejectsMissingRanksAndMissingOrExtraTeams() {
        var event = startRoundWithThree("result-shape");
        var ids = registrations(event.id());
        var challenge = service.createChallenge(event.id(), key("result-shape-1"), ids.get(1));
        var active = service.acceptChallenge(event.id(), challenge.challengeId(), key("result-shape-2"));
        finishTournamentGame(active.publicGameId(), 1, 2);
        GameState game = games.findById(active.publicGameId());
        var originalTeams = new ArrayList<>(game.teams);

        game.teams.get(1).rank = 0;
        game.version++;
        games.save(game);
        assertCode(INVALID_TRANSITION, () -> service.consumeChallengeResult(event.id(), challenge.challengeId(), key("result-shape-1")));

        game.teams.get(1).rank = 2;
        game.teams.remove(1);
        game.version++;
        games.save(game);
        assertCode(INVALID_TRANSITION, () -> service.consumeChallengeResult(event.id(), challenge.challengeId(), key("result-shape-1")));

        game.teams.add(originalTeams.get(1));
        game.teams.add(originalTeams.get(0));
        game.version++;
        games.save(game);
        assertCode(INVALID_TRANSITION, () -> service.consumeChallengeResult(event.id(), challenge.challengeId(), key("result-shape-1")));
    }

    @Test
    void closingAllowsAnAlreadyActiveFinishedResultButClosedRejectsIt() {
        var closingEvent = startRoundWithThree("result-closing");
        var ids = registrations(closingEvent.id());
        var challenge = service.createChallenge(closingEvent.id(), key("result-closing-1"), ids.get(1));
        var active = service.acceptChallenge(closingEvent.id(), challenge.challengeId(), key("result-closing-2"));
        setRoundStatus(closingEvent.id(), TournamentRound.Status.CLOSING);
        finishTournamentGame(active.publicGameId(), 1, 2);
        assertEquals(ids.get(0), service.consumeChallengeResult(closingEvent.id(), challenge.challengeId(),
                key("result-closing-1")).winnerRegistrationId());

        var closedEvent = startRoundWithThree("result-closed");
        var closedIds = registrations(closedEvent.id());
        var closedChallenge = service.createChallenge(closedEvent.id(), key("result-closed-1"), closedIds.get(1));
        var closedActive = service.acceptChallenge(closedEvent.id(), closedChallenge.challengeId(), key("result-closed-2"));
        setRoundStatus(closedEvent.id(), TournamentRound.Status.CLOSED);
        finishTournamentGame(closedActive.publicGameId(), 1, 2);
        assertCode(INVALID_TRANSITION, () -> service.consumeChallengeResult(closedEvent.id(),
                closedChallenge.challengeId(), key("result-closed-1")));
    }

    @Test
    void managerCanCloseOnlyAfterDeadlineAndDrainBeforeEliminatingWaitingParticipants() {
        var event = create(5, ApprovalMode.IMMEDIATE);
        List<String> capabilities = List.of(key("force-close-1"), key("force-close-2"),
                key("force-close-3"), key("force-close-4"));
        for (int i = 0; i < capabilities.size(); i++)
            service.apply(event.id(), "Player " + i, capabilities.get(i));
        service.closeRegistration(event.id(), event.organizerToken());
        Instant deadline = Instant.parse("2026-12-03T03:05:00Z");
        service.startRoundOne(event.id(), 3, deadline, event.organizerToken());
        List<String> ids = registrations(event.id());
        var pending = service.createChallenge(event.id(), capabilities.get(0), ids.get(1));
        var accepted = service.createChallenge(event.id(), capabilities.get(2), ids.get(3));
        var active = service.acceptChallenge(event.id(), accepted.challengeId(), capabilities.get(3));

        assertCode(INVALID_TRANSITION, () -> service.closeRoundOne(event.id(), event.organizerToken()));
        assertCode(FORBIDDEN, () -> service.closeRoundOne(event.id(), "wrong-manager"));
        service = new TournamentService(repository, games, new java.security.SecureRandom(),
                Clock.fixed(deadline.plusSeconds(60), ZoneOffset.UTC));

        TournamentRound closing = service.closeRoundOne(event.id(), event.organizerToken());
        assertEquals(TournamentRound.Status.CLOSING, closing.status());
        assertEquals(TournamentChallenge.Status.CANCELLED_BY_ROUND_CLOSE, repository.transact(event.id(), tx ->
                tx.challenge(pending.challengeId()).orElseThrow().status()));
        assertEquals(TournamentChallenge.Status.ACTIVE, repository.transact(event.id(), tx ->
                tx.challenge(accepted.challengeId()).orElseThrow().status()));
        boolean allStillWaiting = repository.transact(event.id(), tx -> tx.roundParticipants(1).stream()
                .allMatch(p -> p.status() == TournamentRoundParticipant.Status.WAITING));
        assertTrue(allStillWaiting);
        assertEquals(TournamentRound.Status.CLOSING,
                service.closeRoundOne(event.id(), event.organizerToken()).status());

        finishTournamentGame(active.publicGameId(), 1, 2);
        TournamentMatchGame result = service.consumeChallengeResult(event.id(), accepted.challengeId(), capabilities.get(2));
        TournamentMatchGame replay = service.consumeChallengeResult(event.id(), accepted.challengeId(), capabilities.get(3));
        assertEquals(result, replay);
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx -> tx.round(1).orElseThrow().status()));
        assertEquals(TournamentRound.Status.CLOSED, service.closeRoundOne(event.id(), event.organizerToken()).status());
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(event.id(), tx ->
                tx.roundParticipant(1, result.winnerRegistrationId()).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED, repository.transact(event.id(), tx ->
                tx.roundParticipant(1, result.loserRegistrationId()).orElseThrow().status()));
    }

    @Test
    void targetTriggeredClosingFinalizesImmediatelyWhenNoApprovedGamesRemainAndPreservesQualified() {
        var event = create(4, ApprovalMode.IMMEDIATE);
        List<String> capabilities = List.of(key("target-finalize-1"), key("target-finalize-2"), key("target-finalize-3"));
        for (int i = 0; i < capabilities.size(); i++) service.apply(event.id(), "Player " + i, capabilities.get(i));
        service.closeRegistration(event.id(), event.organizerToken());
        service.startRoundOne(event.id(), 1, Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken());
        List<String> ids = registrations(event.id());

        for (int i = 0; i < 3; i++) {
            var challenge = service.createChallenge(event.id(), capabilities.get(0), ids.get(1));
            var active = service.acceptChallenge(event.id(), challenge.challengeId(), capabilities.get(1));
            finishTournamentGame(active.publicGameId(), 1, 2);
            service.consumeChallengeResult(event.id(), challenge.challengeId(), capabilities.get(0));
        }

        var rows = repository.transact(event.id(), tx -> tx.roundParticipants(1));
        assertEquals(TournamentRound.Status.CLOSED, repository.transact(event.id(), tx -> tx.round(1).orElseThrow().status()));
        assertEquals(TournamentRoundParticipant.Status.QUALIFIED,
                rows.stream().filter(p -> p.registrationId().equals(ids.get(0))).findFirst().orElseThrow().status());
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED,
                rows.stream().filter(p -> p.registrationId().equals(ids.get(1))).findFirst().orElseThrow().status());
        assertEquals(TournamentRoundParticipant.Status.ELIMINATED,
                rows.stream().filter(p -> p.registrationId().equals(ids.get(2))).findFirst().orElseThrow().status());
    }

    private void setRoundStatus(String tournamentId, TournamentRound.Status status) {
        TournamentRound round = repository.transact(tournamentId, tx -> tx.round(1).orElseThrow());
        repository.transact(tournamentId, tx -> {
            tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(), status,
                    round.targetQualifiers(), round.deadlineAt(), round.startedAt(), null, round.version() + 1));
            return null;
        });
    }

    private void finishTournamentGame(String publicGameId, int t1Rank, int t2Rank) {
        GameState game = games.findById(publicGameId);
        game.status = "FINISHED";
        game.teams.get(0).rank = t1Rank;
        game.teams.get(1).rank = t2Rank;
        game.version++;
        games.save(game);
    }

    private BracketFixture activeBracketFixture(String seed) {
        var event = closedRoundWithQualifiers(seed, 3, 2);
        TournamentBracketMatch scheduled = service.createRoundTwoBracket(event.id(), event.organizerToken())
                .matches().stream().filter(match -> match.status() == TournamentBracketMatch.Status.SCHEDULED)
                .findFirst().orElseThrow();
        service.createOrRecoverBracketGame(event.id(), 2, scheduled.id(), event.organizerToken());
        TournamentBracketMatch active = repository.transact(event.id(), tx -> tx.bracketMatch(2, scheduled.id()).orElseThrow());
        return new BracketFixture(event, active);
    }

    private String capabilityFor(String tournamentId, String registrationId, String seed) {
        int participantNumber = repository.transact(tournamentId, tx -> tx.registrationById(registrationId)
                .orElseThrow().participantNumber());
        return key(seed + "-" + (participantNumber - 1));
    }

    private record BracketFixture(TournamentViews.Created event, TournamentBracketMatch match) { }

    private TournamentViews.Created startRoundWithThree(String seed) {
        var event = create(4, ApprovalMode.IMMEDIATE);
        service.apply(event.id(), "Player 1", key(seed + "-1"));
        service.apply(event.id(), "Player 2", key(seed + "-2"));
        service.apply(event.id(), "Player 3", key(seed + "-3"));
        service.closeRegistration(event.id(), event.organizerToken());
        service.startRoundOne(event.id(), 2, Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken());
        return event;
    }

    private TournamentViews.Created closedRoundWithQualifiers(String seed, int participantCount, int qualifiedCount) {
        var event = create(participantCount, ApprovalMode.IMMEDIATE);
        for (int i = 0; i < participantCount; i++)
            service.apply(event.id(), "Bracket Player " + i, key(seed + "-" + i));
        service.startRoundOne(event.id(), Math.max(1, qualifiedCount),
                Instant.parse("2026-12-03T04:00:00Z"), event.organizerToken());
        Instant startedAt = Instant.parse("2026-12-03T03:00:00Z");
        Instant endedAt = Instant.parse("2026-12-03T03:30:00Z");
        repository.transact(event.id(), tx -> {
            List<TournamentRoundParticipant> roundParticipants = tx.roundParticipants(1);
            for (int i = 0; i < roundParticipants.size(); i++) {
                TournamentRoundParticipant participant = roundParticipants.get(i);
                boolean qualified = i < qualifiedCount;
                tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), 1, participant.registrationId(),
                        qualified ? 3 : 0, qualified ? TournamentRoundParticipant.Status.QUALIFIED
                                : TournamentRoundParticipant.Status.ELIMINATED,
                        participant.createdAt(), participant.version() + 1));
            }
            TournamentRound round = tx.round(1).orElseThrow();
            tx.saveRound(new TournamentRound(event.id(), 1, round.type(), TournamentRound.Status.CLOSED,
                    round.targetQualifiers(), round.deadlineAt(), startedAt, endedAt, round.version() + 1));
            return null;
        });
        return event;
    }

    private TournamentViews.Created completedBracketRound(String seed, int firstRoundEntrants) {
        var event = closedRoundWithQualifiers(seed, firstRoundEntrants, firstRoundEntrants);
        BracketRoundCreated firstBracket = service.createRoundTwoBracket(event.id(), event.organizerToken());
        Instant now = Instant.parse("2026-12-03T03:00:00Z");
        repository.transact(event.id(), tx -> {
            TournamentRound bracketRound = tx.round(2).orElseThrow();
            tx.saveRound(new TournamentRound(event.id(), 2, TournamentRound.Type.KNOCKOUT, bracketRound.status(),
                    bracketRound.targetQualifiers(), bracketRound.deadlineAt(), bracketRound.startedAt(),
                    bracketRound.endedAt(), bracketRound.version() + 1));
            for (TournamentBracketMatch match : firstBracket.matches()) {
                if (match.status() == TournamentBracketMatch.Status.BYE) continue;
                String winnerId = match.participantARegistrationId();
                String loserId = match.participantBRegistrationId();
                TournamentBracketMatch completed = new TournamentBracketMatch(match.id(), event.id(), 2,
                        match.matchOrder(), winnerId, loserId, TournamentBracketMatch.Status.COMPLETED,
                        winnerId, loserId, java.util.UUID.randomUUID().toString(), (long) match.matchOrder(), 1L,
                        now, now, match.createdAt(), match.version() + 1);
                tx.saveBracketMatch(completed);
                for (String registrationId : List.of(winnerId, loserId)) {
                    TournamentRoundParticipant standing = tx.roundParticipant(2, registrationId).orElseThrow();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), 2, registrationId,
                            standing.wins(), registrationId.equals(winnerId)
                                    ? TournamentRoundParticipant.Status.ADVANCED
                                    : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                            standing.createdAt(), standing.version() + 1));
                }
            }
            return null;
        });
        return event;
    }

    private TournamentViews.Created completedSemifinalRound(String seed) {
        var event = completedBracketRound(seed, 8);
        BracketRoundCreated semifinal = service.createNextBracketRound(event.id(), 2, event.organizerToken());
        assertEquals(TournamentRound.Type.SEMIFINAL, semifinal.round().type());
        Instant now = Instant.parse("2026-12-04T03:00:00Z");
        repository.transact(event.id(), tx -> {
            for (TournamentBracketMatch match : semifinal.matches()) {
                String winner = match.participantARegistrationId();
                String loser = match.participantBRegistrationId();
                tx.saveBracketMatch(new TournamentBracketMatch(match.id(), event.id(), 3, match.matchOrder(),
                        winner, loser, TournamentBracketMatch.Status.COMPLETED, winner, loser,
                        java.util.UUID.randomUUID().toString(), (long) match.matchOrder(), 1L, now, now,
                        match.createdAt(), match.version() + 1));
                for (String registrationId : List.of(winner, loser)) {
                    TournamentRoundParticipant standing = tx.roundParticipant(3, registrationId).orElseThrow();
                    tx.saveRoundParticipant(new TournamentRoundParticipant(event.id(), 3, registrationId,
                            0, registrationId.equals(winner) ? TournamentRoundParticipant.Status.ADVANCED
                                    : TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH,
                            standing.createdAt(), standing.version() + 1));
                }
            }
            return null;
        });
        return event;
    }

    private List<String> registrations(String tournamentId) {
        return repository.transact(tournamentId, tx -> tx.registrations().stream()
                .sorted(java.util.Comparator.comparingInt(TournamentRegistration::participantNumber))
                .map(TournamentRegistration::id).toList());
    }

    private TournamentViews.Created create(int capacity, ApprovalMode mode) {
        return service.create("Test tournament", capacity, mode);
    }

    private static String hashForTest(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String key(String seed) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static boolean hasComponent(Class<?> record, String name) {
        for (RecordComponent component : record.getRecordComponents()) if (component.getName().equals(name)) return true;
        return false;
    }

    private static void assertCode(TournamentException.Code code, Runnable action) {
        TournamentException exception = assertThrows(TournamentException.class, action::run);
        assertEquals(code, exception.code());
    }
}

