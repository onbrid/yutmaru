package com.onbrid.yutmaru.tournament;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.Duration;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.onbrid.yutmaru.tournament.TournamentException.Code.*;
import static com.onbrid.yutmaru.tournament.TournamentViews.*;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.InMemoryGameRepository;
import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameService;

/** Domain operations for recruitment and registration; HTTP concerns are intentionally outside T01. */
public final class TournamentService {
    private static final Duration CHALLENGE_TTL = Duration.ofMinutes(10);
    private final TournamentRepository repository;
    private final GameRepository games;
    private final GameService gameService;
    private final SecureRandom random;
    private final Clock clock;

    public TournamentService(TournamentRepository repository) {
        this(repository, new InMemoryGameRepository(), new SecureRandom(), Clock.systemUTC());
    }

    TournamentService(TournamentRepository repository, SecureRandom random, Clock clock) {
        this(repository, new InMemoryGameRepository(), random, clock);
    }

    public TournamentService(TournamentRepository repository, GameRepository games) {
        this(repository, games, new GameService(games), new SecureRandom(), Clock.systemUTC());
    }

    public TournamentService(TournamentRepository repository, GameRepository games, GameService gameService) {
        this(repository, games, gameService, new SecureRandom(), Clock.systemUTC());
    }

    TournamentService(TournamentRepository repository, GameRepository games, SecureRandom random, Clock clock) {
        this(repository, games, new GameService(games), random, clock);
    }

    TournamentService(TournamentRepository repository, GameRepository games, GameService gameService,
                      SecureRandom random, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.games = Objects.requireNonNull(games);
        this.gameService = Objects.requireNonNull(gameService);
        this.random = Objects.requireNonNull(random);
        this.clock = Objects.requireNonNull(clock);
    }

    public RoundStarted startRoundOne(String tournamentId, int targetQualifiers, Instant deadlineAt,
                                      String managerCapability) {
        if (targetQualifiers < 1 || deadlineAt == null) throw new TournamentException(INVALID_REQUEST);
        Instant now = clock.instant();
        if (!deadlineAt.isAfter(now)) throw new TournamentException(INVALID_REQUEST);
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            if (tournament.status() != TournamentStatus.REGISTRATION_CLOSED || tx.round(1).isPresent())
                throw new TournamentException(INVALID_TRANSITION);
            List<TournamentRegistration> registrations = tx.registrations();
            if (registrations.stream().anyMatch(r -> r.status() == RegistrationStatus.PENDING))
                throw new TournamentException(INVALID_TRANSITION);
            List<TournamentRegistration> confirmed = registrations.stream()
                    .filter(r -> r.status() == RegistrationStatus.CONFIRMED)
                    .sorted(java.util.Comparator.comparingInt(TournamentRegistration::participantNumber)).toList();
            if (confirmed.size() < 2 || targetQualifiers > confirmed.size())
                throw new TournamentException(INVALID_REQUEST);
            TournamentRound round = new TournamentRound(tournamentId, 1,
                    TournamentRound.Type.RANDOM_LEAGUE, TournamentRound.Status.ACTIVE,
                    targetQualifiers, deadlineAt, now, null, 0);
            tx.saveRound(round);
            for (TournamentRegistration registration : confirmed) {
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, registration.id(),
                        0, TournamentRoundParticipant.Status.WAITING, now, 0));
            }
            appendEvent(tx, tournamentId, "ROUND_STARTED", "ORGANIZER", "manager", "ROUND", "1",
                    null, TournamentRound.Status.ACTIVE.name(), "RANDOM_LEAGUE;target=" + targetQualifiers);
            return new RoundStarted(round, confirmed.size());
        });
    }

    public WaitingPool waitingPool(String tournamentId, String participantCapability) {
        String hash = hashRequiredSecret(participantCapability);
        Instant now = clock.instant();
        String callerId = repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (round.status() == TournamentRound.Status.CLOSED)
                throw new TournamentException(INVALID_TRANSITION);
            return registrationByCapability(tx, hash).id();
        });
        recoverAcceptedChallenges(tournamentId, callerId);
        return repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            TournamentRegistration caller = registrationByCapability(tx, hash);
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (round.status() != TournamentRound.Status.ACTIVE
                    && !(round.status() == TournamentRound.Status.CLOSING
                    && tx.challenges(1).stream().anyMatch(c -> (c.status() == TournamentChallenge.Status.ACCEPTED
                    || c.status() == TournamentChallenge.Status.ACTIVE)
                    && (c.challengerParticipantId().equals(caller.id())
                    || c.challengedParticipantId().equals(caller.id())))))
                throw new TournamentException(INVALID_TRANSITION);
            expirePendingChallenges(tx, tournamentId, now);
            TournamentRoundParticipant me = tx.roundParticipant(1, caller.id())
                    .orElseThrow(() -> new TournamentException(FORBIDDEN));
            List<TournamentChallenge> locked = lockedChallenges(tx);
            List<ChallengeSummary> incoming = locked.stream()
                    .filter(c -> c.status() == TournamentChallenge.Status.PENDING
                            && c.challengedParticipantId().equals(caller.id()))
                    .map(c -> challengeSummary(tx, c, c.challengerParticipantId())).toList();
            List<ChallengeSummary> outgoing = locked.stream()
                    .filter(c -> c.status() == TournamentChallenge.Status.PENDING
                            && c.challengerParticipantId().equals(caller.id()))
                    .map(c -> challengeSummary(tx, c, c.challengedParticipantId())).toList();
            List<ChallengeSummary> active = locked.stream()
                    .filter(c -> (c.status() == TournamentChallenge.Status.ACCEPTED
                            || c.status() == TournamentChallenge.Status.ACTIVE)
                            && (c.challengerParticipantId().equals(caller.id())
                            || c.challengedParticipantId().equals(caller.id())))
                    .map(c -> challengeSummary(tx, c, otherParticipant(c, caller.id()))).toList();
            if (me.status() != TournamentRoundParticipant.Status.WAITING || involved(locked, caller.id()))
                return new WaitingPool(roundParticipantView(tx, me, locked), List.of(), incoming, outgoing, active);
            List<RoundParticipant> opponents = tx.roundParticipants(1).stream()
                    .filter(p -> !p.registrationId().equals(caller.id()))
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.WAITING)
                    .filter(p -> !involved(locked, p.registrationId()))
                    .sorted(java.util.Comparator.comparingInt(p -> tx.registrationById(p.registrationId())
                            .orElseThrow().participantNumber()))
                    .map(p -> roundParticipantView(tx, p, locked)).toList();
            return new WaitingPool(roundParticipantView(tx, me, locked), opponents, incoming, outgoing, active);
        });
    }

    public ChallengeView createChallenge(String tournamentId, String participantCapability, String opponentRegistrationId) {
        if (opponentRegistrationId == null || opponentRegistrationId.isBlank()) throw new TournamentException(INVALID_REQUEST);
        String hash = hashRequiredSecret(participantCapability);
        Instant now = clock.instant();
        return repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            requireActiveRoundOne(tx);
            expirePendingChallenges(tx, tournamentId, now);
            TournamentRegistration challenger = registrationByCapability(tx, hash);
            TournamentRegistration opponent = tx.registrationById(opponentRegistrationId)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (challenger.id().equals(opponent.id())) throw new TournamentException(INVALID_REQUEST);
            if (challenger.status() != RegistrationStatus.CONFIRMED || opponent.status() != RegistrationStatus.CONFIRMED)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentRoundParticipant own = tx.roundParticipant(1, challenger.id()).orElseThrow(() -> new TournamentException(FORBIDDEN));
            TournamentRoundParticipant theirs = tx.roundParticipant(1, opponent.id()).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (own.status() != TournamentRoundParticipant.Status.WAITING
                    || theirs.status() != TournamentRoundParticipant.Status.WAITING
                    || involved(lockedChallenges(tx), challenger.id()) || involved(lockedChallenges(tx), opponent.id()))
                throw new TournamentException(INVALID_TRANSITION);
            TournamentChallenge challenge = new TournamentChallenge(UUID.randomUUID().toString(), tournamentId,
                    challenger.id(), opponent.id(), now, now.plus(CHALLENGE_TTL), null, null,
                    TournamentChallenge.Status.PENDING);
            tx.saveChallenge(challenge);
            appendEvent(tx, tournamentId, "CHALLENGE_CREATED", "PARTICIPANT", challenger.id(), "CHALLENGE",
                    challenge.challengeId(), null, challenge.status().name(), "CHALLENGE_REQUESTED");
            return challengeView(challenge);
        });
    }

    public ChallengeView acceptChallenge(String tournamentId, String challengeId, String participantCapability) {
        return transitionChallenge(tournamentId, challengeId, participantCapability, ChallengeAction.ACCEPT);
    }

    public ChallengeView declineChallenge(String tournamentId, String challengeId, String participantCapability) {
        return transitionChallenge(tournamentId, challengeId, participantCapability, ChallengeAction.DECLINE);
    }

    public ChallengeView cancelChallenge(String tournamentId, String challengeId, String participantCapability) {
        return transitionChallenge(tournamentId, challengeId, participantCapability, ChallengeAction.CANCEL);
    }

    /** Admits only one of this accepted challenge's participants to their server-defined seat. */
    public GameState joinChallengeGame(String tournamentId, String challengeId,
                                       String participantCapability, String deviceId) {
        String capabilityHash = hashRequiredSecret(participantCapability);
        TournamentSeat seat = repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            TournamentRegistration participant = registrationByCapability(tx, capabilityHash);
            if (participant.status() != RegistrationStatus.CONFIRMED)
                throw new TournamentException(FORBIDDEN);
            TournamentChallenge challenge = tx.challenge(challengeId)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (challenge.status() != TournamentChallenge.Status.ACTIVE || challenge.gameId() == null)
                throw new TournamentException(INVALID_TRANSITION);
            String teamId;
            if (participant.id().equals(challenge.challengerParticipantId())) teamId = "T1";
            else if (participant.id().equals(challenge.challengedParticipantId())) teamId = "T2";
            else throw new TournamentException(FORBIDDEN);
            GameRepository.TournamentGameIdentity identity =
                    games.findTournamentGameIdentityByPersistedId(challenge.gameId());
            if (identity == null || !identity.challengeId().toString().equals(challenge.challengeId()))
                throw new TournamentException(INVALID_TRANSITION);
            return new TournamentSeat(identity.publicGameId(), teamId, participant.displayName());
        });
        return gameService.joinTournamentParticipant(seat.publicGameId, deviceId, seat.teamId, seat.displayName);
    }

    /** Admits a registered participant only to their fixed A/B seat in the specified active bracket match. */
    public GameState joinBracketMatch(String tournamentId, int roundNo, String matchId,
            String participantCapability, String deviceId) {
        String capabilityHash = hashRequiredSecret(participantCapability);
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            TournamentRegistration participant = registrationByCapability(tx, capabilityHash);
            if (participant.status() != RegistrationStatus.CONFIRMED)
                throw new TournamentException(FORBIDDEN);
            TournamentRound round = tx.round(roundNo).orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (round.status() != TournamentRound.Status.ACTIVE)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentBracketMatch match = tx.bracketMatch(roundNo, matchId)
                    .filter(candidate -> candidate.tournamentId().equals(tournament.id()))
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (match.status() != TournamentBracketMatch.Status.ACTIVE
                    || match.publicGameId() == null || match.gameId() == null)
                throw new TournamentException(INVALID_TRANSITION);
            String teamId;
            if (participant.id().equals(match.participantARegistrationId())) teamId = "T1";
            else if (participant.id().equals(match.participantBRegistrationId())) teamId = "T2";
            else throw new TournamentException(FORBIDDEN);
            GameRepository.TournamentBracketGameIdentity identity =
                    games.findTournamentBracketGameIdentityByMatchId(parseUuid(match.id()));
            if (identity == null || !identity.bracketMatchId().toString().equals(match.id())
                    || !identity.publicGameId().equals(match.publicGameId())
                    || identity.persistedGameId() != match.gameId())
                throw new TournamentException(INVALID_TRANSITION);
            return gameService.joinTournamentBracketParticipant(match.id(), identity.publicGameId(), deviceId,
                    teamId, participant.displayName());
        });
    }

    /** Consumes a bracket game's server result once; the caller can only be a participant in that match. */
    public TournamentBracketMatch consumeBracketMatchResult(String tournamentId, int roundNo, String matchId,
            String participantCapability) {
        if (roundNo < 2) throw new TournamentException(INVALID_REQUEST);
        String capabilityHash = hashRequiredSecret(participantCapability);
        UUID matchUuid = parseUuid(matchId);
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            TournamentRegistration actor = registrationByCapability(tx, capabilityHash);
            TournamentBracketMatch match = tx.bracketMatch(roundNo, matchId)
                    .filter(candidate -> candidate.tournamentId().equals(tournament.id()))
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (!match.containsParticipant(actor.id())) throw new TournamentException(FORBIDDEN);

            if (match.status() == TournamentBracketMatch.Status.COMPLETED) return match;
            TournamentRound round = tx.round(roundNo).orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (tournament.status() == TournamentStatus.CANCELLED
                    || tournament.status() == TournamentStatus.COMPLETED
                    || round.status() != TournamentRound.Status.ACTIVE
                    || match.status() != TournamentBracketMatch.Status.ACTIVE
                    || match.publicGameId() == null || match.gameId() == null)
                throw new TournamentException(INVALID_TRANSITION);

            TournamentRegistration participantA = tx.registrationById(match.participantARegistrationId())
                    .filter(row -> row.status() == RegistrationStatus.CONFIRMED)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            TournamentRegistration participantB = tx.registrationById(match.participantBRegistrationId())
                    .filter(row -> row.status() == RegistrationStatus.CONFIRMED)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            TournamentRoundParticipant standingA = tx.roundParticipant(roundNo, participantA.id())
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            TournamentRoundParticipant standingB = tx.roundParticipant(roundNo, participantB.id())
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (standingA.status() != TournamentRoundParticipant.Status.ACTIVE
                    || standingB.status() != TournamentRoundParticipant.Status.ACTIVE)
                throw new TournamentException(INVALID_TRANSITION);

            GameRepository.TournamentBracketGameIdentity identity;
            try {
                identity = games.findTournamentBracketGameIdentityByMatchId(matchUuid);
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException corrupt) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            if (identity == null || !matchUuid.equals(identity.bracketMatchId())
                    || !match.publicGameId().equals(identity.publicGameId())
                    || identity.persistedGameId() != match.gameId())
                throw new TournamentException(INVALID_TRANSITION);

            GameRepository.TournamentBracketGameSnapshot snapshot;
            try {
                snapshot = games.findFinishedTournamentBracketGameSnapshot(matchUuid, match.publicGameId());
            } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException invalidSnapshot) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            if (snapshot == null || !identity.equals(snapshot.identity())
                    || !"FINISHED".equals(snapshot.game().status)
                    || !match.publicGameId().equals(snapshot.game().id))
                throw new TournamentException(INVALID_TRANSITION);

            var teams = snapshot.game().teams;
            if (teams == null || teams.size() != 2) throw new TournamentException(INVALID_TRANSITION);
            var teamById = new java.util.HashMap<String, com.onbrid.yutmaru.api.GameModels.Team>();
            var ranks = new java.util.HashSet<Integer>();
            for (var team : teams) {
                if (team == null || team.id == null || (!team.id.equals("T1") && !team.id.equals("T2"))
                        || teamById.putIfAbsent(team.id, team) != null || !ranks.add(team.rank))
                    throw new TournamentException(INVALID_TRANSITION);
            }
            if (!teamById.keySet().equals(java.util.Set.of("T1", "T2"))
                    || !ranks.equals(java.util.Set.of(1, 2))
                    || !hasExactRoster(teamById.get("T1"), participantA.displayName())
                    || !hasExactRoster(teamById.get("T2"), participantB.displayName()))
                throw new TournamentException(INVALID_TRANSITION);

            String winnerId = teamById.get("T1").rank == 1 ? participantA.id() : participantB.id();
            String loserId = winnerId.equals(participantA.id()) ? participantB.id() : participantA.id();
            TournamentBracketMatch completed = new TournamentBracketMatch(match.id(), match.tournamentId(),
                    match.roundNo(), match.matchOrder(), match.participantARegistrationId(),
                    match.participantBRegistrationId(), TournamentBracketMatch.Status.COMPLETED,
                    winnerId, loserId, match.publicGameId(), match.gameId(), snapshot.persistedVersion(),
                    snapshot.endedAt(), clock.instant(), match.createdAt(), match.version() + 1);

            TournamentRoundParticipant winner = winnerId.equals(participantA.id()) ? standingA : standingB;
            TournamentRoundParticipant loser = loserId.equals(participantA.id()) ? standingA : standingB;
            tx.saveBracketMatch(completed);
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, roundNo, winner.registrationId(),
                    winner.wins(), TournamentRoundParticipant.Status.ADVANCED, winner.createdAt(), winner.version() + 1));
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, roundNo, loser.registrationId(),
                    loser.wins(), TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH, loser.createdAt(), loser.version() + 1));
            appendEvent(tx, tournamentId, "BRACKET_MATCH_RESULT_CONSUMED", "PARTICIPANT", actor.id(),
                    "BRACKET_MATCH", match.id(), match.status().name(), completed.status().name(),
                    "WINNER:" + winnerId + ";LOSER:" + loserId + ";GAME_VERSION:" + snapshot.persistedVersion());
            completeTournamentFromPlacementResults(tx, tournament, roundNo);
            return completed;
        });
    }

    private static boolean hasExactRoster(com.onbrid.yutmaru.api.GameModels.Team team, String expectedName) {
        return team != null && team.participantCapacity == 1 && team.participants != null
                && team.participants.size() == 1 && Objects.equals(team.participants.get(0), expectedName);
    }

    private static UUID parseUuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equals(value)) throw new IllegalArgumentException("non-canonical UUID");
            return parsed;
        } catch (RuntimeException invalid) {
            throw new TournamentException(INVALID_TRANSITION);
        }
    }

    /** Consumes a finished challenge result from the authoritative game snapshot; callers cannot submit a winner. */
    public TournamentMatchGame consumeChallengeResult(String tournamentId, String challengeId,
                                                       String participantCapability) {
        String capabilityHash = hashRequiredSecret(participantCapability);
        return repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            TournamentRegistration actor = registrationByCapability(tx, capabilityHash);
            TournamentChallenge challenge = tx.challenge(challengeId)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (!actor.id().equals(challenge.challengerParticipantId())
                    && !actor.id().equals(challenge.challengedParticipantId()))
                throw new TournamentException(FORBIDDEN);

            TournamentMatchGame existing = tx.matchGameByChallengeId(challengeId).orElse(null);
            if (existing != null) {
                if (challenge.status() != TournamentChallenge.Status.COMPLETED
                        || !Objects.equals(challenge.gameId(), existing.gameId()))
                    throw new TournamentException(INVALID_TRANSITION);
                return existing;
            }

            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if ((round.status() != TournamentRound.Status.ACTIVE && round.status() != TournamentRound.Status.CLOSING)
                    || challenge.status() != TournamentChallenge.Status.ACTIVE || challenge.gameId() == null)
                throw new TournamentException(INVALID_TRANSITION);

            GameRepository.TournamentGameIdentity identity = games.findTournamentGameIdentityByPersistedId(challenge.gameId());
            if (identity == null || !identity.challengeId().toString().equals(challengeId)
                    || identity.persistedGameId() != challenge.gameId())
                throw new TournamentException(INVALID_TRANSITION);
            GameRepository.TournamentGameSnapshot snapshot;
            try {
                snapshot = games.findFinishedTournamentGameSnapshot(identity.challengeId(), identity.publicGameId());
            } catch (GameRepository.TournamentGameSnapshotException invalidSnapshot) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            if (!snapshot.identity().equals(identity)) throw new TournamentException(INVALID_TRANSITION);

            var teams = snapshot.game().teams;
            if (teams == null || teams.size() != 2) throw new TournamentException(INVALID_TRANSITION);
            var teamById = new java.util.HashMap<String, com.onbrid.yutmaru.api.GameModels.Team>();
            var ranks = new java.util.HashSet<Integer>();
            for (var team : teams) {
                if (team == null || team.id == null || (!team.id.equals("T1") && !team.id.equals("T2"))
                        || teamById.putIfAbsent(team.id, team) != null || !ranks.add(team.rank))
                    throw new TournamentException(INVALID_TRANSITION);
            }
            if (!teamById.keySet().equals(java.util.Set.of("T1", "T2")) || !ranks.equals(java.util.Set.of(1, 2)))
                throw new TournamentException(INVALID_TRANSITION);

            String t1Participant = challenge.challengerParticipantId();
            String t2Participant = challenge.challengedParticipantId();
            String winner = teamById.get("T1").rank == 1 ? t1Participant : t2Participant;
            String loser = winner.equals(t1Participant) ? t2Participant : t1Participant;
            if (tx.matchGameByGameId(challenge.gameId()).isPresent())
                throw new TournamentException(INVALID_TRANSITION);
            TournamentRoundParticipant winnerRow = tx.roundParticipant(1, winner)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            TournamentRoundParticipant loserRow = tx.roundParticipant(1, loser)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (winnerRow.status() != TournamentRoundParticipant.Status.WAITING
                    && winnerRow.status() != TournamentRoundParticipant.Status.QUALIFIED)
                throw new TournamentException(INVALID_TRANSITION);
            if (loserRow.status() != TournamentRoundParticipant.Status.WAITING
                    && loserRow.status() != TournamentRoundParticipant.Status.QUALIFIED)
                throw new TournamentException(INVALID_TRANSITION);

            Instant now = clock.instant();
            TournamentMatchGame result = new TournamentMatchGame(challenge.challengeId(), identity.publicGameId(),
                    challenge.gameId(), tournamentId, 1, winner, loser, snapshot.persistedVersion(),
                    snapshot.endedAt(), now);
            tx.saveMatchGame(result);
            tx.saveChallenge(challenge.complete());
            int wins = winnerRow.wins() + 1;
            TournamentRoundParticipant.Status winnerStatus = wins >= 3
                    ? TournamentRoundParticipant.Status.QUALIFIED : winnerRow.status();
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, winner, wins, winnerStatus,
                    winnerRow.createdAt(), winnerRow.version() + 1));
            TournamentRoundParticipant.Status loserStatus = loserRow.status() == TournamentRoundParticipant.Status.QUALIFIED
                    ? TournamentRoundParticipant.Status.QUALIFIED : TournamentRoundParticipant.Status.WAITING;
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, loser, loserRow.wins(), loserStatus,
                    loserRow.createdAt(), loserRow.version() + 1));
            appendEvent(tx, tournamentId, "CHALLENGE_RESULT_CONSUMED", "SYSTEM", "game-result", "CHALLENGE",
                    challengeId, challenge.status().name(), TournamentChallenge.Status.COMPLETED.name(),
                    "WINNER:" + winner + ";LOSER:" + loser + ";GAME_VERSION:" + snapshot.persistedVersion());
            if (winnerStatus == TournamentRoundParticipant.Status.QUALIFIED
                    && winnerRow.status() != TournamentRoundParticipant.Status.QUALIFIED)
                appendEvent(tx, tournamentId, "PARTICIPANT_QUALIFIED", "SYSTEM", "round-one", "REGISTRATION",
                        winner, Integer.toString(winnerRow.wins()), Integer.toString(wins), "THREE_WINS");

            long qualified = tx.roundParticipants(1).stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.QUALIFIED).count();
            if (round.status() == TournamentRound.Status.ACTIVE && qualified >= round.targetQualifiers())
                beginRoundOneClosing(tx, round, "QUALIFIER_TARGET_REACHED", now);
            finalizeRoundOneIfDrained(tx, tournamentId, now);
            return result;
        });
    }

    /** Manager closes round one after its deadline; accepted games are drained before elimination. */
    public TournamentRound closeRoundOne(String tournamentId, String managerCapability) {
        Instant now = clock.instant();
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (round.status() == TournamentRound.Status.CLOSED) return round;
            if (round.status() == TournamentRound.Status.ACTIVE) {
                if (now.isBefore(round.deadlineAt())) throw new TournamentException(INVALID_TRANSITION);
                beginRoundOneClosing(tx, round, "MANAGER_CLOSED_AFTER_DEADLINE", now);
            } else if (round.status() != TournamentRound.Status.CLOSING) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            finalizeRoundOneIfDrained(tx, tournamentId, now);
            return tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
        });
    }

    /** Completes tournaments that finish Round 1 with zero or one qualifier. */
    public TournamentFinalized finalizeRoundOne(String tournamentId, String managerCapability) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (round.status() != TournamentRound.Status.CLOSED)
                throw new TournamentException(INVALID_TRANSITION);

            if (tournament.status() == TournamentStatus.COMPLETED) {
                List<TournamentEvent> completionEvents = tx.tournamentEvents().stream()
                        .filter(e -> e.action().equals("TOURNAMENT_COMPLETED")
                                && e.entityType().equals("TOURNAMENT") && e.entityId().equals(tournamentId)
                                && TournamentStatus.COMPLETED.name().equals(e.stateAfter()))
                        .toList();
                if (completionEvents.size() != 1) throw new TournamentException(INVALID_TRANSITION);
                String reason = completionEvents.get(0).reason();
                String champion = "NO_QUALIFIERS".equals(reason) ? null
                        : reason != null && reason.startsWith("CHAMPION:") && reason.length() > 9
                        ? reason.substring(9) : null;
                if (reason == null || (!reason.equals("NO_QUALIFIERS") && champion == null))
                    throw new TournamentException(INVALID_TRANSITION);
                return new TournamentFinalized(TournamentStatus.COMPLETED, champion, true);
            }
            if (tournament.status() != TournamentStatus.REGISTRATION_CLOSED || tx.round(2).isPresent())
                throw new TournamentException(INVALID_TRANSITION);

            List<TournamentRoundParticipant> participants = tx.roundParticipants(1);
            if (participants.stream().anyMatch(p -> p.status() != TournamentRoundParticipant.Status.QUALIFIED
                    && p.status() != TournamentRoundParticipant.Status.ELIMINATED))
                throw new TournamentException(INVALID_TRANSITION);
            List<String> qualifiers = participants.stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.QUALIFIED)
                    .map(TournamentRoundParticipant::registrationId).toList();
            if (qualifiers.size() > 1) throw new TournamentException(INVALID_TRANSITION);

            String champion = qualifiers.isEmpty() ? null : qualifiers.get(0);
            for (TournamentRoundParticipant participant : participants) {
                TournamentRegistration registration = tx.registrationById(participant.registrationId())
                        .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
                tx.saveFinalStanding(new TournamentFinalStanding(tournamentId, registration.id(),
                        registration.id().equals(champion) ? 1 : null, participant.wins(),
                        registration.id().equals(champion) ? null : 1, null));
            }
            Tournament completed = tournament.withState(TournamentStatus.COMPLETED, tournament.manuallyClosed());
            tx.saveTournament(completed);
            appendEvent(tx, tournamentId, "TOURNAMENT_COMPLETED", "ORGANIZER", "manager", "TOURNAMENT",
                    tournamentId, tournament.status().name(), TournamentStatus.COMPLETED.name(),
                    champion == null ? "NO_QUALIFIERS" : "CHAMPION:" + champion);
            return new TournamentFinalized(TournamentStatus.COMPLETED, champion, false);
        });
    }

    private void finalizeRoundOneIfDrained(TournamentRepository.Transaction tx, String tournamentId, Instant now) {
        TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
        if (round.status() != TournamentRound.Status.CLOSING) return;
        boolean outstanding = tx.challenges(1).stream().anyMatch(c ->
                c.status() == TournamentChallenge.Status.ACCEPTED
                        || c.status() == TournamentChallenge.Status.ACTIVE);
        if (outstanding) return;

        for (TournamentRoundParticipant participant : tx.roundParticipants(1)) {
            if (participant.status() != TournamentRoundParticipant.Status.WAITING) continue;
            tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 1, participant.registrationId(),
                    participant.wins(), TournamentRoundParticipant.Status.ELIMINATED,
                    participant.createdAt(), participant.version() + 1));
            appendEvent(tx, tournamentId, "PARTICIPANT_ELIMINATED", "SYSTEM", "round-one", "REGISTRATION",
                    participant.registrationId(), TournamentRoundParticipant.Status.WAITING.name(),
                    TournamentRoundParticipant.Status.ELIMINATED.name(), "ROUND_ONE_CLOSED_WITHOUT_THREE_WINS");
        }
        TournamentRound closed = new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(), round.startedAt(),
                now, round.version() + 1);
        tx.saveRound(closed);
        appendEvent(tx, tournamentId, "ROUND_CLOSED", "SYSTEM", "round-one", "ROUND", "1",
                TournamentRound.Status.CLOSING.name(), TournamentRound.Status.CLOSED.name(), "ALL_APPROVED_GAMES_DRAINED");
    }

    private void beginRoundOneClosing(TournamentRepository.Transaction tx, TournamentRound round,
                                      String reason, Instant now) {
        if (round.status() != TournamentRound.Status.ACTIVE) return;
        TournamentRound closing = new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                TournamentRound.Status.CLOSING, round.targetQualifiers(), round.deadlineAt(), round.startedAt(),
                null, round.version() + 1);
        tx.saveRound(closing);
        appendEvent(tx, round.tournamentId(), "ROUND_CLOSING", "SYSTEM", "round-one", "ROUND", "1",
                TournamentRound.Status.ACTIVE.name(), TournamentRound.Status.CLOSING.name(), reason);
        for (TournamentChallenge pending : tx.challenges(1)) {
            if (pending.status() != TournamentChallenge.Status.PENDING) continue;
            TournamentChallenge cancelled = pending.cancelByRoundClose(now);
            tx.saveChallenge(cancelled);
            boolean expired = cancelled.status() == TournamentChallenge.Status.EXPIRED;
            appendEvent(tx, round.tournamentId(), expired ? "CHALLENGE_EXPIRED" : "CHALLENGE_CANCELLED_BY_ROUND_CLOSE",
                    "SYSTEM", "round-one", "CHALLENGE", pending.challengeId(), pending.status().name(),
                    cancelled.status().name(), expired ? "TTL_ELAPSED" : reason);
        }
    }

    private record TournamentSeat(String publicGameId, String teamId, String displayName) { }

    public Standings roundOneStandings(String tournamentId, String managerCapability) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(NOT_FOUND));
            expirePendingChallenges(tx, tournamentId, clock.instant());
            List<TournamentChallenge> locked = lockedChallenges(tx);
            List<RoundParticipant> standings = tx.roundParticipants(1).stream()
                    .sorted(java.util.Comparator.comparingInt(p -> tx.registrationById(p.registrationId())
                            .orElseThrow().participantNumber()))
                    .map(p -> roundParticipantView(tx, p, locked)).toList();
            return new Standings(round, standings, locked.size());
        });
    }

    /** Creates round two once, using only round-one qualifiers and a single secure shuffle. */
    public BracketRoundCreated createRoundTwoBracket(String tournamentId, String managerCapability) {
        Instant now = clock.instant();
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            if (tournament.status() != TournamentStatus.REGISTRATION_CLOSED)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentRound roundOne = tx.round(1)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (roundOne.status() != TournamentRound.Status.CLOSED)
                throw new TournamentException(INVALID_TRANSITION);

            TournamentRound storedRound = tx.round(2).orElse(null);
            if (storedRound != null) {
                return bracketRoundResult(tx, storedRound, true);
            }

            List<TournamentRoundParticipant> qualifiers = tx.roundParticipants(1).stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.QUALIFIED)
                    .sorted(java.util.Comparator.comparingInt(p -> tx.registrationById(p.registrationId())
                            .orElseThrow(() -> new TournamentException(INVALID_TRANSITION)).participantNumber()))
                    .toList();
            int count = qualifiers.size();
            if (count < 2) throw new TournamentException(INVALID_REQUEST);

            List<TournamentRoundParticipant> draw = new ArrayList<>(qualifiers);
            Collections.shuffle(draw, random);
            TournamentRound.Type type = switch (count) {
                case 2 -> TournamentRound.Type.FINAL;
                case 3 -> TournamentRound.Type.KNOCKOUT;
                case 4 -> TournamentRound.Type.SEMIFINAL;
                default -> TournamentRound.Type.KNOCKOUT;
            };
            TournamentRound roundTwo = new TournamentRound(tournamentId, 2, type,
                    TournamentRound.Status.ACTIVE, count == 2 ? 1 : (count + 1) / 2, null, now, null, 0);
            tx.saveRound(roundTwo);

            String byeParticipant = count % 2 == 1 ? draw.get(0).registrationId() : null;
            for (TournamentRoundParticipant qualifier : draw) {
                boolean advancesByBye = qualifier.registrationId().equals(byeParticipant);
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, 2,
                        qualifier.registrationId(), 0, advancesByBye
                        ? TournamentRoundParticipant.Status.ADVANCED
                        : TournamentRoundParticipant.Status.ACTIVE, now, 0));
            }

            int matchOrder = 1;
            if (byeParticipant != null) {
                tx.saveBracketMatch(new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId,
                        2, matchOrder++, byeParticipant, null, TournamentBracketMatch.Status.BYE,
                        byeParticipant, null, null, null, null, null, null, now, 0));
            }
            for (int i = byeParticipant == null ? 0 : 1; i < draw.size(); i += 2) {
                String participantA = draw.get(i).registrationId();
                String participantB = draw.get(i + 1).registrationId();
                tx.saveBracketMatch(new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId,
                        2, matchOrder++, participantA, participantB, TournamentBracketMatch.Status.SCHEDULED,
                        null, null, null, null, null, null, null, now, 0));
            }
            appendEvent(tx, tournamentId, "BRACKET_ROUND_CREATED", "ORGANIZER", "manager", "ROUND", "2",
                    null, roundTwo.type().name(), "QUALIFIERS=" + count);
            return bracketRoundResult(tx, roundTwo, false);
        });
    }

    /** Rebuilds every persisted knockout round for a confirmed participant or the organizer. */
    public BracketSnapshot participantBracket(String tournamentId, String participantCapability) {
        String capabilityHash = hashRequiredSecret(participantCapability);
        return repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            TournamentRegistration participant = registrationByCapability(tx, capabilityHash);
            if (participant.status() != RegistrationStatus.CONFIRMED) throw new TournamentException(FORBIDDEN);
            return bracketSnapshot(tx);
        });
    }

    public BracketSnapshot managerBracket(String tournamentId, String managerCapability) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            return bracketSnapshot(tx);
        });
    }

    private static BracketSnapshot bracketSnapshot(TournamentRepository.Transaction tx) {
        Map<String, TournamentRegistration> registrations = tx.registrations().stream()
                .collect(java.util.stream.Collectors.toMap(TournamentRegistration::id, registration -> registration));
        List<BracketRoundSnapshot> rounds = tx.rounds().stream()
                .filter(round -> round.type() != TournamentRound.Type.RANDOM_LEAGUE)
                .map(round -> {
                    List<BracketParticipantSnapshot> participants = tx.roundParticipants(round.roundNo()).stream()
                            .sorted(java.util.Comparator.comparingInt(p -> {
                                TournamentRegistration registration = registrations.get(p.registrationId());
                                if (registration == null) throw new TournamentException(INVALID_TRANSITION);
                                return registration.participantNumber();
                            }))
                            .map(p -> {
                                TournamentRegistration registration = registrations.get(p.registrationId());
                                if (registration == null) throw new TournamentException(INVALID_TRANSITION);
                                return new BracketParticipantSnapshot(registration.id(), registration.participantNumber(),
                                        registration.displayName(), p.status());
                            }).toList();
                    List<BracketMatchSnapshot> matches = tx.bracketMatches(round.roundNo()).stream()
                            .sorted(java.util.Comparator.comparingInt(TournamentBracketMatch::matchOrder))
                            .map(match -> new BracketMatchSnapshot(match.id(), match.matchOrder(),
                                    match.participantARegistrationId(), match.participantBRegistrationId(),
                                    match.status(), match.winnerRegistrationId(), match.loserRegistrationId(),
                                    match.publicGameId()))
                            .toList();
                    return new BracketRoundSnapshot(round.roundNo(), round.type(), round.status(),
                            round.targetQualifiers(), round.deadlineAt(), round.startedAt(), round.endedAt(),
                            round.version(), participants, matches);
                }).toList();
        List<FinalStandingSnapshot> finalStandings = tx.finalStandings().stream()
                .sorted(Comparator.comparing(TournamentFinalStanding::finalRank,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(TournamentFinalStanding::registrationId))
                .map(standing -> {
                    TournamentRegistration registration = registrations.get(standing.registrationId());
                    if (registration == null) throw new TournamentException(INVALID_TRANSITION);
                    return new FinalStandingSnapshot(registration.id(), registration.participantNumber(),
                            registration.displayName(), standing.finalRank(), standing.roundOneWins(),
                            standing.eliminationRoundNo(), standing.eliminationMatchId());
                }).toList();
        return new BracketSnapshot(rounds, finalStandings);
    }

    /** Persists placement facts and completion atomically with the consumed final result. */
    private void completeTournamentFromPlacementResults(TournamentRepository.Transaction tx,
            Tournament tournament, int consumedRoundNo) {
        TournamentRound consumedRound = tx.round(consumedRoundNo).orElseThrow(
                () -> new TournamentException(INVALID_TRANSITION));
        if (consumedRound.type() != TournamentRound.Type.FINAL
                && consumedRound.type() != TournamentRound.Type.THIRD_PLACE) return;

        TournamentRound finalRound = tx.rounds().stream()
                .filter(round -> round.type() == TournamentRound.Type.FINAL)
                .findFirst().orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
        TournamentRound thirdPlaceRound = tx.rounds().stream()
                .filter(round -> round.type() == TournamentRound.Type.THIRD_PLACE)
                .findFirst().orElse(null);
        if (tournament.status() == TournamentStatus.COMPLETED) return;

        boolean hadSemifinal = tx.rounds().stream()
                .anyMatch(round -> round.type() == TournamentRound.Type.SEMIFINAL);
        if (hadSemifinal && thirdPlaceRound == null)
            throw new TournamentException(INVALID_TRANSITION);

        if (!placementRoundHasFinishedMatch(tx, finalRound)
                || thirdPlaceRound != null && !placementRoundHasFinishedMatch(tx, thirdPlaceRound)) return;

        Map<Integer, String> ranked = new java.util.HashMap<>();
        addPlacementRanks(tx, finalRound, 1, ranked);
        if (thirdPlaceRound != null) addPlacementRanks(tx, thirdPlaceRound, 3, ranked);
        if (ranked.size() != (thirdPlaceRound == null ? 2 : 4)
                || new HashSet<>(ranked.values()).size() != ranked.size())
            throw new TournamentException(INVALID_TRANSITION);

        Instant now = clock.instant();
        closePlacementRound(tx, finalRound, now);
        if (thirdPlaceRound != null) closePlacementRound(tx, thirdPlaceRound, now);
        List<TournamentRoundParticipant> roundOneParticipants = tx.roundParticipants(1);
        Map<String, Integer> roundOneWins = new java.util.HashMap<>();
        for (TournamentRoundParticipant participant : roundOneParticipants)
            roundOneWins.put(participant.registrationId(), participant.wins());

        Map<String, TournamentBracketMatch> eliminationMatches = new java.util.HashMap<>();
        Map<String, Integer> eliminationRounds = new java.util.HashMap<>();
        for (TournamentRound round : tx.rounds().stream()
                .filter(candidate -> candidate.roundNo() > 1)
                .sorted(Comparator.comparingInt(TournamentRound::roundNo)).toList()) {
            for (TournamentBracketMatch bracketMatch : tx.bracketMatches(round.roundNo())) {
                if (bracketMatch.status() == TournamentBracketMatch.Status.COMPLETED
                        && bracketMatch.loserRegistrationId() != null) {
                    eliminationMatches.put(bracketMatch.loserRegistrationId(), bracketMatch);
                    eliminationRounds.put(bracketMatch.loserRegistrationId(), round.roundNo());
                }
            }
        }
        for (TournamentRegistration registration : tx.registrations()) {
            if (registration.status() != RegistrationStatus.CONFIRMED) continue;
            TournamentRoundParticipant roundOne = tx.roundParticipant(1, registration.id()).orElse(null);
            if (roundOne == null) throw new TournamentException(INVALID_TRANSITION);
            TournamentBracketMatch elimination = eliminationMatches.get(registration.id());
            Integer eliminationRound = eliminationRounds.get(registration.id());
            Integer finalRank = ranked.entrySet().stream()
                    .filter(entry -> entry.getValue().equals(registration.id()))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            if (finalRank != null) {
                elimination = null;
                eliminationRound = null;
            }
            if (elimination == null && roundOne != null
                    && finalRank == null
                    && roundOne.status() == TournamentRoundParticipant.Status.ELIMINATED)
                eliminationRound = 1;
            if (finalRank == null && eliminationRound == null)
                throw new TournamentException(INVALID_TRANSITION);
            tx.saveFinalStanding(new TournamentFinalStanding(tournament.id(), registration.id(),
                    finalRank,
                    roundOneWins.getOrDefault(registration.id(), 0), eliminationRound,
                    elimination == null ? null : elimination.id()));
        }

        tx.saveTournament(tournament.withState(TournamentStatus.COMPLETED, tournament.manuallyClosed()));
        appendEvent(tx, tournament.id(), "TOURNAMENT_COMPLETED", "SYSTEM", "placement-results", "TOURNAMENT",
                tournament.id(), tournament.status().name(), TournamentStatus.COMPLETED.name(),
                "CHAMPION:" + ranked.get(1));
    }

    private static boolean placementRoundHasFinishedMatch(TournamentRepository.Transaction tx,
                                                            TournamentRound round) {
        List<TournamentBracketMatch> matches = tx.bracketMatches(round.roundNo());
        return round.status() == TournamentRound.Status.ACTIVE && matches.size() == 1
                && matches.get(0).status() == TournamentBracketMatch.Status.COMPLETED
                && matches.get(0).winnerRegistrationId() != null
                && matches.get(0).loserRegistrationId() != null
                && matches.get(0).resultConsumedAt() != null;
    }

    private static void addPlacementRanks(TournamentRepository.Transaction tx, TournamentRound round,
                                          int winnerRank, Map<Integer, String> ranked) {
        TournamentBracketMatch match = tx.bracketMatches(round.roundNo()).get(0);
        if (ranked.putIfAbsent(winnerRank, match.winnerRegistrationId()) != null
                || ranked.putIfAbsent(winnerRank + 1, match.loserRegistrationId()) != null)
            throw new TournamentException(INVALID_TRANSITION);
    }

    private static void closePlacementRound(TournamentRepository.Transaction tx, TournamentRound round,
                                            Instant now) {
        if (round.status() == TournamentRound.Status.CLOSED) return;
        tx.saveRound(new TournamentRound(round.tournamentId(), round.roundNo(), round.type(),
                TournamentRound.Status.CLOSED, round.targetQualifiers(), round.deadlineAt(),
                round.startedAt(), now, round.version() + 1));
    }

    private BracketRoundCreated bracketRoundResult(TournamentRepository.Transaction tx, TournamentRound round,
                                                    boolean replayed) {
        List<TournamentRoundParticipant> participants = tx.roundParticipants(round.roundNo()).stream()
                .sorted(java.util.Comparator.comparingInt(p -> tx.registrationById(p.registrationId())
                        .orElseThrow(() -> new TournamentException(INVALID_TRANSITION)).participantNumber()))
                .toList();
        return new BracketRoundCreated(round, participants, tx.bracketMatches(round.roundNo()), replayed);
    }

    /** Both placement rounds created after a completed semifinal, as one aggregate operation. */
    public record SemifinalFollowUps(BracketRoundCreated finalRound, BracketRoundCreated thirdPlaceRound,
                                     boolean replayed) { }

    /** Closes a completed semifinal and atomically creates the final and third-place rounds. */
    public SemifinalFollowUps createSemifinalFollowUps(String tournamentId, int semifinalRoundNo,
                                                       String managerCapability) {
        if (semifinalRoundNo < 2 || semifinalRoundNo > Integer.MAX_VALUE - 2)
            throw new TournamentException(INVALID_REQUEST);
        Instant now = clock.instant();
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            if (tournament.status() == TournamentStatus.CANCELLED)
                throw new TournamentException(INVALID_TRANSITION);

            TournamentRound semifinal = tx.round(semifinalRoundNo)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (semifinal.type() != TournamentRound.Type.SEMIFINAL)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentRound finalExisting = tx.round(semifinalRoundNo + 1).orElse(null);
            TournamentRound thirdExisting = tx.round(semifinalRoundNo + 2).orElse(null);
            if (finalExisting != null || thirdExisting != null) {
                boolean activePair = finalExisting != null && thirdExisting != null
                        && finalExisting.status() == TournamentRound.Status.ACTIVE
                        && thirdExisting.status() == TournamentRound.Status.ACTIVE;
                boolean completedPair = finalExisting != null && thirdExisting != null
                        && finalExisting.status() == TournamentRound.Status.CLOSED
                        && thirdExisting.status() == TournamentRound.Status.CLOSED;
                if (finalExisting == null || thirdExisting == null
                        || semifinal.status() != TournamentRound.Status.CLOSED
                        || finalExisting.type() != TournamentRound.Type.FINAL
                        || thirdExisting.type() != TournamentRound.Type.THIRD_PLACE
                        || (tournament.status() == TournamentStatus.COMPLETED
                                ? !completedPair : !activePair))
                    throw new TournamentException(INVALID_TRANSITION);
                if (!placementSlotsMatchSemifinal(tx, semifinal, finalExisting, thirdExisting)
                        || completedPair && (!validCompletedPlacementRound(tx, finalExisting,
                        TournamentRound.Type.FINAL) || !validCompletedPlacementRound(tx, thirdExisting,
                        TournamentRound.Type.THIRD_PLACE)))
                    throw new TournamentException(INVALID_TRANSITION);
                return new SemifinalFollowUps(bracketRoundResult(tx, finalExisting, true),
                        bracketRoundResult(tx, thirdExisting, true), true);
            }
            if (tournament.status() == TournamentStatus.COMPLETED)
                throw new TournamentException(INVALID_TRANSITION);
            if (semifinal.status() != TournamentRound.Status.ACTIVE)
                throw new TournamentException(INVALID_TRANSITION);

            List<TournamentBracketMatch> semifinals = tx.bracketMatches(semifinalRoundNo);
            if (semifinals.size() != 2 || semifinals.stream().anyMatch(match ->
                    match.status() != TournamentBracketMatch.Status.COMPLETED
                            || match.winnerRegistrationId() == null || match.loserRegistrationId() == null
                            || match.resultGameVersion() == null || match.resultGameEndedAt() == null
                            || match.resultConsumedAt() == null))
                throw new TournamentException(INVALID_TRANSITION);

            List<TournamentRoundParticipant> standings = tx.roundParticipants(semifinalRoundNo);
            List<TournamentRoundParticipant> winners = standings.stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.ADVANCED).toList();
            List<TournamentRoundParticipant> losers = standings.stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH).toList();
            Set<String> winnerIds = new HashSet<>();
            Set<String> loserIds = new HashSet<>();
            for (TournamentBracketMatch match : semifinals) {
                if (!winnerIds.add(match.winnerRegistrationId()) || !loserIds.add(match.loserRegistrationId())
                        || match.winnerRegistrationId().equals(match.loserRegistrationId())
                        || !match.containsParticipant(match.winnerRegistrationId())
                        || !match.containsParticipant(match.loserRegistrationId()))
                    throw new TournamentException(INVALID_TRANSITION);
            }
            Set<String> advancedIds = winners.stream().map(TournamentRoundParticipant::registrationId)
                    .collect(java.util.stream.Collectors.toSet());
            Set<String> eliminatedIds = losers.stream().map(TournamentRoundParticipant::registrationId)
                    .collect(java.util.stream.Collectors.toSet());
            if (standings.size() != 4 || winners.size() != 2 || losers.size() != 2
                    || !advancedIds.equals(winnerIds) || !eliminatedIds.equals(loserIds))
                throw new TournamentException(INVALID_TRANSITION);

            Comparator<TournamentRoundParticipant> byParticipantNumber = Comparator.comparingInt(p ->
                    tx.registrationById(p.registrationId()).orElseThrow(
                            () -> new TournamentException(INVALID_TRANSITION)).participantNumber());
            winners = winners.stream().sorted(byParticipantNumber).toList();
            losers = losers.stream().sorted(byParticipantNumber).toList();
            int finalNo = semifinalRoundNo + 1;
            int thirdNo = semifinalRoundNo + 2;
            TournamentRound closed = new TournamentRound(semifinal.tournamentId(), semifinal.roundNo(),
                    semifinal.type(), TournamentRound.Status.CLOSED, semifinal.targetQualifiers(),
                    semifinal.deadlineAt(), semifinal.startedAt(), now, semifinal.version() + 1);
            TournamentRound finalRound = new TournamentRound(tournamentId, finalNo, TournamentRound.Type.FINAL,
                    TournamentRound.Status.ACTIVE, 1, null, now, null, 0);
            TournamentRound thirdRound = new TournamentRound(tournamentId, thirdNo, TournamentRound.Type.THIRD_PLACE,
                    TournamentRound.Status.ACTIVE, 1, null, now, null, 0);
            tx.saveRound(closed);
            tx.saveRound(finalRound);
            tx.saveRound(thirdRound);
            for (TournamentRoundParticipant participant : winners)
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, finalNo,
                        participant.registrationId(), 0, TournamentRoundParticipant.Status.ACTIVE, now, 0));
            for (TournamentRoundParticipant participant : losers)
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, thirdNo,
                        participant.registrationId(), 0, TournamentRoundParticipant.Status.ACTIVE, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId, finalNo, 1,
                    winners.get(0).registrationId(), winners.get(1).registrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null, null, null, null, now, 0));
            tx.saveBracketMatch(new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId, thirdNo, 1,
                    losers.get(0).registrationId(), losers.get(1).registrationId(),
                    TournamentBracketMatch.Status.SCHEDULED, null, null, null, null, null, null, null, now, 0));
            appendEvent(tx, tournamentId, "SEMIFINAL_FOLLOW_UPS_CREATED", "ORGANIZER", "manager", "ROUND",
                    Integer.toString(semifinalRoundNo), null, "FINAL_AND_THIRD_PLACE",
                    "FINAL_ROUND=" + finalNo + "; THIRD_PLACE_ROUND=" + thirdNo);
            return new SemifinalFollowUps(bracketRoundResult(tx, finalRound, false),
                    bracketRoundResult(tx, thirdRound, false), false);
        });
    }

    /** Closes a completed knockout round and creates the next draw atomically. */
    public BracketRoundCreated createNextBracketRound(String tournamentId, int previousRoundNo,
                                                       String managerCapability) {
        if (previousRoundNo < 2) throw new TournamentException(INVALID_REQUEST);
        Instant now = clock.instant();
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            if (tournament.status() == TournamentStatus.CANCELLED
                    || tournament.status() == TournamentStatus.COMPLETED)
                throw new TournamentException(INVALID_TRANSITION);

            TournamentRound previous = tx.round(previousRoundNo)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (previous.type() == TournamentRound.Type.SEMIFINAL)
                throw new TournamentException(INVALID_TRANSITION);
            if (previous.type() != TournamentRound.Type.KNOCKOUT)
                throw new TournamentException(INVALID_TRANSITION);

            int nextRoundNo = previousRoundNo + 1;
            TournamentRound storedNext = tx.round(nextRoundNo).orElse(null);
            if (storedNext != null) {
                if (previous.status() != TournamentRound.Status.CLOSED
                        || !validNextBracketReplay(tx, previous, storedNext))
                    throw new TournamentException(INVALID_TRANSITION);
                return bracketRoundResult(tx, storedNext, true);
            }
            if (previous.status() != TournamentRound.Status.ACTIVE
                    || tx.bracketMatches(previousRoundNo).isEmpty()
                    || tx.bracketMatches(previousRoundNo).stream().anyMatch(match ->
                            match.status() != TournamentBracketMatch.Status.COMPLETED
                                    && match.status() != TournamentBracketMatch.Status.BYE))
                throw new TournamentException(INVALID_TRANSITION);

            List<TournamentRoundParticipant> advanced = tx.roundParticipants(previousRoundNo).stream()
                    .filter(p -> p.status() == TournamentRoundParticipant.Status.ADVANCED)
                    .sorted(java.util.Comparator.comparingInt(p -> tx.registrationById(p.registrationId())
                            .orElseThrow(() -> new TournamentException(INVALID_TRANSITION)).participantNumber()))
                    .toList();
            int count = advanced.size();
            if (count < 2) throw new TournamentException(INVALID_TRANSITION);

            List<TournamentRoundParticipant> draw = new ArrayList<>(advanced);
            Collections.shuffle(draw, random);
            TournamentRound.Type type = switch (count) {
                case 2 -> TournamentRound.Type.FINAL;
                case 4 -> TournamentRound.Type.SEMIFINAL;
                default -> TournamentRound.Type.KNOCKOUT;
            };
            int targetQualifiers = (count + 1) / 2;
            TournamentRound next = new TournamentRound(tournamentId, nextRoundNo, type,
                    TournamentRound.Status.ACTIVE, targetQualifiers, null, now, null, 0);
            TournamentRound closedPrevious = new TournamentRound(previous.tournamentId(), previous.roundNo(),
                    previous.type(), TournamentRound.Status.CLOSED, previous.targetQualifiers(),
                    previous.deadlineAt(), previous.startedAt(), now, previous.version() + 1);

            String byeParticipant = count % 2 == 1 ? selectByeParticipant(draw).registrationId() : null;
            tx.saveRound(closedPrevious);
            tx.saveRound(next);
            for (TournamentRoundParticipant participant : draw) {
                boolean advancesByBye = participant.registrationId().equals(byeParticipant);
                tx.saveRoundParticipant(new TournamentRoundParticipant(tournamentId, nextRoundNo,
                        participant.registrationId(), 0, advancesByBye
                        ? TournamentRoundParticipant.Status.ADVANCED
                        : TournamentRoundParticipant.Status.ACTIVE, now, 0));
            }

            int matchOrder = 1;
            if (byeParticipant != null) {
                tx.saveBracketMatch(new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId,
                        nextRoundNo, matchOrder++, byeParticipant, null, TournamentBracketMatch.Status.BYE,
                        byeParticipant, null, null, null, null, null, null, now, 0));
            }
            List<TournamentRoundParticipant> pairedEntrants = draw.stream()
                    .filter(participant -> !participant.registrationId().equals(byeParticipant)).toList();
            for (int i = 0; i < pairedEntrants.size(); i += 2) {
                String participantA = pairedEntrants.get(i).registrationId();
                String participantB = pairedEntrants.get(i + 1).registrationId();
                tx.saveBracketMatch(new TournamentBracketMatch(UUID.randomUUID().toString(), tournamentId,
                        nextRoundNo, matchOrder++, participantA, participantB,
                        TournamentBracketMatch.Status.SCHEDULED, null, null, null, null, null, null, null, now, 0));
            }
            appendEvent(tx, tournamentId, "BRACKET_ROUND_CREATED", "ORGANIZER", "manager", "ROUND",
                    Integer.toString(nextRoundNo), null, type.name(),
                    "PREVIOUS_ROUND=" + previousRoundNo + "; ADVANCED=" + count);
            return bracketRoundResult(tx, next, false);
        });
    }

    private boolean validNextBracketReplay(TournamentRepository.Transaction tx, TournamentRound previous,
                                           TournamentRound next) {
        List<TournamentRoundParticipant> advanced = tx.roundParticipants(previous.roundNo()).stream()
                .filter(p -> p.status() == TournamentRoundParticipant.Status.ADVANCED).toList();
        int count = advanced.size();
        if (count < 2) return false;
        TournamentRound.Type expectedType = switch (count) {
            case 2 -> TournamentRound.Type.FINAL;
            case 4 -> TournamentRound.Type.SEMIFINAL;
            default -> TournamentRound.Type.KNOCKOUT;
        };
        List<TournamentRoundParticipant> participants = tx.roundParticipants(next.roundNo());
        List<TournamentBracketMatch> matches = tx.bracketMatches(next.roundNo());
        Set<String> expectedIds = advanced.stream().map(TournamentRoundParticipant::registrationId)
                .collect(java.util.stream.Collectors.toSet());
        Set<String> participantIds = participants.stream().map(TournamentRoundParticipant::registrationId)
                .collect(java.util.stream.Collectors.toSet());
        if (next.roundNo() != previous.roundNo() + 1 || next.type() != expectedType
                || (next.status() != TournamentRound.Status.ACTIVE && next.status() != TournamentRound.Status.CLOSED)
                || next.targetQualifiers() != (count + 1) / 2 || participants.size() != count
                || participantIds.size() != count || !participantIds.equals(expectedIds)) return false;

        Set<String> slottedIds = new HashSet<>();
        int byeCount = 0;
        int scheduledCount = 0;
        for (TournamentBracketMatch match : matches) {
            if (match.roundNo() != next.roundNo()) return false;
            if (match.status() == TournamentBracketMatch.Status.BYE) {
                byeCount++;
                String participantId = match.participantARegistrationId() != null
                        ? match.participantARegistrationId() : match.participantBRegistrationId();
                if (!Objects.equals(match.winnerRegistrationId(), participantId)
                        || !slottedIds.add(participantId)) return false;
            } else if (match.status() == TournamentBracketMatch.Status.SCHEDULED
                    || match.status() == TournamentBracketMatch.Status.ACTIVE
                    || match.status() == TournamentBracketMatch.Status.COMPLETED) {
                scheduledCount++;
                if (match.participantARegistrationId() == null || match.participantBRegistrationId() == null
                        || !slottedIds.add(match.participantARegistrationId())
                        || !slottedIds.add(match.participantBRegistrationId())) return false;
                if (match.status() == TournamentBracketMatch.Status.COMPLETED) {
                    for (TournamentRoundParticipant participant : participants) {
                        if (participant.registrationId().equals(match.winnerRegistrationId())
                                && participant.status() != TournamentRoundParticipant.Status.ADVANCED
                                || participant.registrationId().equals(match.loserRegistrationId())
                                && participant.status() != TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH)
                            return false;
                    }
                }
            } else return false;
        }
        if (byeCount != count % 2 || scheduledCount != count / 2 || matches.size() != byeCount + scheduledCount
                || !slottedIds.equals(expectedIds)) return false;
        if (next.status() == TournamentRound.Status.CLOSED && matches.stream().anyMatch(match ->
                match.status() != TournamentBracketMatch.Status.COMPLETED
                        && match.status() != TournamentBracketMatch.Status.BYE)) return false;
        for (TournamentRoundParticipant participant : participants) {
            boolean bye = matches.stream().anyMatch(match -> match.status() == TournamentBracketMatch.Status.BYE
                    && match.containsParticipant(participant.registrationId()));
            if (bye && participant.status() != TournamentRoundParticipant.Status.ADVANCED) return false;
            boolean completed = matches.stream().anyMatch(match ->
                    match.status() == TournamentBracketMatch.Status.COMPLETED
                            && match.containsParticipant(participant.registrationId()));
            if (completed) {
                TournamentBracketMatch result = matches.stream().filter(match ->
                        match.status() == TournamentBracketMatch.Status.COMPLETED
                                && match.containsParticipant(participant.registrationId())).findFirst().orElseThrow();
                if (participant.registrationId().equals(result.winnerRegistrationId())
                        ? participant.status() != TournamentRoundParticipant.Status.ADVANCED
                        : participant.status() != TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH)
                    return false;
            } else if (!bye && participant.status() != TournamentRoundParticipant.Status.ACTIVE) return false;
        }
        return true;
    }

    private boolean placementSlotsMatchSemifinal(TournamentRepository.Transaction tx, TournamentRound semifinal,
                                                 TournamentRound finalRound, TournamentRound thirdPlaceRound) {
        if (semifinal.status() != TournamentRound.Status.CLOSED) return false;
        List<TournamentBracketMatch> semifinalMatches = tx.bracketMatches(semifinal.roundNo());
        if (semifinalMatches.size() != 2 || semifinalMatches.stream().anyMatch(match ->
                match.status() != TournamentBracketMatch.Status.COMPLETED)) return false;
        Set<String> winners = semifinalMatches.stream().map(TournamentBracketMatch::winnerRegistrationId)
                .collect(java.util.stream.Collectors.toSet());
        Set<String> losers = semifinalMatches.stream().map(TournamentBracketMatch::loserRegistrationId)
                .collect(java.util.stream.Collectors.toSet());
        if (winners.size() != 2 || losers.size() != 2 || winners.stream().anyMatch(Objects::isNull)
                || losers.stream().anyMatch(Objects::isNull)) return false;
        Set<String> advanced = tx.roundParticipants(semifinal.roundNo()).stream()
                .filter(p -> p.status() == TournamentRoundParticipant.Status.ADVANCED)
                .map(TournamentRoundParticipant::registrationId).collect(java.util.stream.Collectors.toSet());
        Set<String> eliminated = tx.roundParticipants(semifinal.roundNo()).stream()
                .filter(p -> p.status() == TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH)
                .map(TournamentRoundParticipant::registrationId).collect(java.util.stream.Collectors.toSet());
        if (!winners.equals(advanced) || !losers.equals(eliminated)) return false;
        Set<String> finalEntrants = tx.roundParticipants(finalRound.roundNo()).stream()
                .map(TournamentRoundParticipant::registrationId).collect(java.util.stream.Collectors.toSet());
        Set<String> thirdEntrants = tx.roundParticipants(thirdPlaceRound.roundNo()).stream()
                .map(TournamentRoundParticipant::registrationId).collect(java.util.stream.Collectors.toSet());
        List<TournamentBracketMatch> finalMatches = tx.bracketMatches(finalRound.roundNo());
        List<TournamentBracketMatch> thirdMatches = tx.bracketMatches(thirdPlaceRound.roundNo());
        return winners.equals(finalEntrants) && losers.equals(thirdEntrants)
                && hasExactPair(finalMatches, winners) && hasExactPair(thirdMatches, losers);
    }

    private boolean hasExactPair(List<TournamentBracketMatch> matches, Set<String> expected) {
        if (matches.size() != 1 || expected.size() != 2) return false;
        TournamentBracketMatch match = matches.get(0);
        return match.participantARegistrationId() != null && match.participantBRegistrationId() != null
                && !match.participantARegistrationId().equals(match.participantBRegistrationId())
                && Set.of(match.participantARegistrationId(), match.participantBRegistrationId()).equals(expected);
    }

    private boolean validCompletedPlacementRound(TournamentRepository.Transaction tx, TournamentRound round,
                                                 TournamentRound.Type expectedType) {
        if (round.type() != expectedType || round.status() != TournamentRound.Status.CLOSED
                || round.targetQualifiers() != 1) return false;
        List<TournamentRoundParticipant> participants = tx.roundParticipants(round.roundNo());
        List<TournamentBracketMatch> matches = tx.bracketMatches(round.roundNo());
        if (participants.size() != 2 || matches.size() != 1) return false;
        TournamentBracketMatch match = matches.get(0);
        if (match.status() != TournamentBracketMatch.Status.COMPLETED
                || match.winnerRegistrationId() == null || match.loserRegistrationId() == null
                || match.resultGameVersion() == null || match.resultGameEndedAt() == null
                || match.resultConsumedAt() == null) return false;
        Set<String> participantIds = participants.stream().map(TournamentRoundParticipant::registrationId)
                .collect(java.util.stream.Collectors.toSet());
        if (participantIds.size() != 2 || !participantIds.contains(match.winnerRegistrationId())
                || !participantIds.contains(match.loserRegistrationId())
                || !match.containsParticipant(match.winnerRegistrationId())
                || !match.containsParticipant(match.loserRegistrationId())) return false;
        return participants.stream().allMatch(participant ->
                participant.registrationId().equals(match.winnerRegistrationId())
                        ? participant.status() == TournamentRoundParticipant.Status.ADVANCED
                        : participant.registrationId().equals(match.loserRegistrationId())
                        && participant.status() == TournamentRoundParticipant.Status.ELIMINATED_BY_MATCH);
    }

    /** Kept isolated so tournament bye policy can be changed without altering draw construction. */
    private TournamentRoundParticipant selectByeParticipant(List<TournamentRoundParticipant> draw) {
        return draw.get(random.nextInt(draw.size()));
    }

    /** Creates one 1:1 game for a scheduled bracket match, or recovers its already-persisted game. */
    public BracketGameStarted createOrRecoverBracketGame(String tournamentId, int roundNo, String matchId,
                                                          String managerCapability) {
        if (roundNo < 2) throw new TournamentException(INVALID_REQUEST);
        UUID matchUuid;
        try {
            matchUuid = UUID.fromString(matchId);
            if (!matchUuid.toString().equals(matchId)) throw new IllegalArgumentException("non-canonical UUID");
        } catch (RuntimeException invalid) {
            throw new TournamentException(INVALID_REQUEST);
        }
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, managerCapability);
            if (tournament.status() == TournamentStatus.CANCELLED
                    || tournament.status() == TournamentStatus.COMPLETED)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentRound round = tx.round(roundNo).orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (round.status() != TournamentRound.Status.ACTIVE)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentBracketMatch match = tx.bracketMatch(roundNo, matchId)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (!match.tournamentId().equals(tournamentId)) throw new TournamentException(NOT_FOUND);
            if (match.status() != TournamentBracketMatch.Status.SCHEDULED
                    && match.status() != TournamentBracketMatch.Status.ACTIVE)
                throw new TournamentException(INVALID_TRANSITION);

            GameRepository.TournamentBracketGameIdentity existing =
                    games.findTournamentBracketGameIdentityByMatchId(matchUuid);
            if (match.status() == TournamentBracketMatch.Status.ACTIVE) {
                if (existing == null || !existing.publicGameId().equals(match.publicGameId())
                        || existing.persistedGameId() != match.gameId())
                    throw new TournamentException(INVALID_TRANSITION);
                return new BracketGameStarted(match.id(), existing.publicGameId(), match.status(), true);
            }
            if (existing != null && match.publicGameId() != null
                    && (!existing.publicGameId().equals(match.publicGameId())
                    || existing.persistedGameId() != match.gameId()))
                throw new TournamentException(INVALID_TRANSITION);

            TournamentRegistration first = tx.registrationById(match.participantARegistrationId())
                    .filter(r -> r.status() == RegistrationStatus.CONFIRMED)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            TournamentRegistration second = tx.registrationById(match.participantBRegistrationId())
                    .filter(r -> r.status() == RegistrationStatus.CONFIRMED)
                    .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            GameState requested = TournamentGameFactory.create(tournament.rules(),
                    first.displayName(), second.displayName(), match.createdAt());
            if (existing != null) requested.id = existing.publicGameId();
            GameRepository.TournamentBracketGame created;
            try {
                created = games.createOrGetTournamentBracketGame(matchUuid, requested);
            } catch (IllegalArgumentException | IllegalStateException | java.util.NoSuchElementException conflict) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            TournamentBracketMatch active = new TournamentBracketMatch(match.id(), match.tournamentId(),
                    match.roundNo(), match.matchOrder(), match.participantARegistrationId(),
                    match.participantBRegistrationId(), TournamentBracketMatch.Status.ACTIVE, null, null,
                    created.identity().publicGameId(), created.identity().persistedGameId(), null, null, null,
                    match.createdAt(), match.version() + 1);
            tx.saveBracketMatch(active);
            appendEvent(tx, tournamentId, existing == null ? "BRACKET_GAME_CREATED" : "BRACKET_GAME_RECOVERED",
                    "ORGANIZER", "manager", "BRACKET_MATCH", match.id(), match.status().name(),
                    active.status().name(), existing == null ? "GAME_CREATED" : "PERSISTED_GAME_RECOVERED");
            return new BracketGameStarted(match.id(), created.identity().publicGameId(), active.status(),
                    existing != null);
        });
    }

    private ChallengeView transitionChallenge(String tournamentId, String challengeId, String capability,
                                               ChallengeAction action) {
        String hash = hashRequiredSecret(capability);
        Instant now = clock.instant();
        ChallengeOutcome outcome = repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            TournamentRegistration actor = registrationByCapability(tx, hash);
            TournamentChallenge challenge = tx.challenge(challengeId).orElseThrow(() -> new TournamentException(NOT_FOUND));
            String expected = action == ChallengeAction.CANCEL ? challenge.challengerParticipantId()
                    : challenge.challengedParticipantId();
            if (!actor.id().equals(expected)) throw new TournamentException(FORBIDDEN);
            if (challenge.status() == TournamentChallenge.Status.PENDING && !now.isBefore(challenge.expiresAt())) {
                TournamentChallenge expired = challenge.expire(now);
                tx.saveChallenge(expired);
                appendEvent(tx, tournamentId, "CHALLENGE_EXPIRED", "SYSTEM", "clock", "CHALLENGE",
                        challengeId, challenge.status().name(), expired.status().name(), "TTL_ELAPSED");
                return new ChallengeOutcome(null, CHALLENGE_EXPIRED);
            }
            boolean acceptedRetry = action == ChallengeAction.ACCEPT
                    && (challenge.status() == TournamentChallenge.Status.ACCEPTED
                    || challenge.status() == TournamentChallenge.Status.ACTIVE);
            if (round.status() != TournamentRound.Status.ACTIVE
                    && !(round.status() == TournamentRound.Status.CLOSING && acceptedRetry))
                throw new TournamentException(INVALID_TRANSITION);
            if (action == ChallengeAction.ACCEPT && challenge.status() == TournamentChallenge.Status.ACTIVE)
                return new ChallengeOutcome(challenge, null);
            TournamentChallenge changed;
            try {
                changed = switch (action) {
                    case ACCEPT -> challenge.accept(actor.id(), now);
                    case DECLINE -> challenge.decline(actor.id(), now);
                    case CANCEL -> challenge.cancel(actor.id(), now);
                };
            } catch (IllegalStateException | IllegalArgumentException invalid) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            if (changed != challenge) {
                tx.saveChallenge(changed);
                appendEvent(tx, tournamentId, "CHALLENGE_" + changed.status().name(), "PARTICIPANT", actor.id(),
                        "CHALLENGE", challengeId, challenge.status().name(), changed.status().name(), action.name());
            }
            return new ChallengeOutcome(changed, null);
        });
        if (outcome.error != null) throw new TournamentException(outcome.error);
        if (action == ChallengeAction.ACCEPT) {
            recoverAcceptedChallenges(tournamentId, hash, true);
            return repository.transact(tournamentId, tx -> challengeView(tx,
                    tx.challenge(challengeId).orElseThrow(() -> new TournamentException(NOT_FOUND))));
        }
        return challengeView(outcome.challenge);
    }

    /** Completes the second, independently committed half of acceptance, safely on retries. */
    private void recoverAcceptedChallenges(String tournamentId, String participantIdOrTokenHash) {
        recoverAcceptedChallenges(tournamentId, participantIdOrTokenHash, false);
    }

    private void recoverAcceptedChallenges(String tournamentId, String value, boolean tokenHash) {
        List<AcceptedGameRequest> accepted = repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            String participantId = tokenHash
                    ? registrationByCapability(tx, value).id()
                    : value;
            return tx.challenges(1).stream()
                    .filter(challenge -> challenge.status() == TournamentChallenge.Status.ACCEPTED
                            && (challenge.challengerParticipantId().equals(participantId)
                            || challenge.challengedParticipantId().equals(participantId)))
                    .map(challenge -> acceptedGameRequest(tx, challenge)).toList();
        });
        for (AcceptedGameRequest request : accepted) activateAcceptedChallenge(tournamentId, request);
    }

    private AcceptedGameRequest acceptedGameRequest(TournamentRepository.Transaction tx, TournamentChallenge challenge) {
        Tournament tournament = requireTournament(tx);
        TournamentRegistration first = tx.registrationById(challenge.challengerParticipantId())
                .filter(registration -> registration.status() == RegistrationStatus.CONFIRMED)
                .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
        TournamentRegistration second = tx.registrationById(challenge.challengedParticipantId())
                .filter(registration -> registration.status() == RegistrationStatus.CONFIRMED)
                .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
        return new AcceptedGameRequest(challenge.challengeId(), first.displayName(), second.displayName(), tournament.rules());
    }

    private void activateAcceptedChallenge(String tournamentId, AcceptedGameRequest request) {
        GameState requestedGame = TournamentGameFactory.create(request.rules, request.firstPlayer, request.secondPlayer);
        repository.transact(tournamentId, tx -> {
            TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
            if (round.status() != TournamentRound.Status.ACTIVE
                    && round.status() != TournamentRound.Status.CLOSING)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentChallenge current = tx.challenge(request.challengeId)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (current.status() != TournamentChallenge.Status.ACCEPTED
                    && current.status() != TournamentChallenge.Status.ACTIVE)
                throw new TournamentException(INVALID_TRANSITION);
            GameRepository.TournamentGame game = games.createOrGetTournamentGame(
                    UUID.fromString(request.challengeId), requestedGame);
            if (current.status() == TournamentChallenge.Status.ACTIVE) {
                if (current.gameId() != game.identity().persistedGameId())
                    throw new TournamentException(INVALID_TRANSITION);
                return null;
            }
            TournamentChallenge active;
            try {
                active = current.activate(game.identity().persistedGameId());
            } catch (IllegalStateException | IllegalArgumentException invalid) {
                throw new TournamentException(INVALID_TRANSITION);
            }
            tx.saveChallenge(active);
            appendEvent(tx, tournamentId, "CHALLENGE_ACTIVE", "SYSTEM", "game-orchestrator", "CHALLENGE",
                    current.challengeId(), current.status().name(), active.status().name(),
                    "GAME_CREATED:" + game.identity().publicGameId());
            return null;
        });
    }

    private record AcceptedGameRequest(String challengeId, String firstPlayer, String secondPlayer,
                                       TournamentRules rules) {}

    private void expirePendingChallenges(TournamentRepository.Transaction tx, String tournamentId, Instant now) {
        for (TournamentChallenge challenge : tx.challenges(1)) {
            if (challenge.status() == TournamentChallenge.Status.PENDING && !now.isBefore(challenge.expiresAt())) {
                TournamentChallenge expired = challenge.expire(now);
                tx.saveChallenge(expired);
                appendEvent(tx, tournamentId, "CHALLENGE_EXPIRED", "SYSTEM", "clock", "CHALLENGE",
                        challenge.challengeId(), challenge.status().name(), expired.status().name(), "TTL_ELAPSED");
            }
        }
    }

    private static TournamentRound requireActiveRoundOne(TournamentRepository.Transaction tx) {
        TournamentRound round = tx.round(1).orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
        if (round.status() != TournamentRound.Status.ACTIVE) throw new TournamentException(INVALID_TRANSITION);
        return round;
    }

    private static TournamentRegistration registrationByCapability(TournamentRepository.Transaction tx, String tokenHash) {
        return tx.registrations().stream().filter(r -> constantTimeEquals(r.participantTokenHash(), tokenHash))
                .findFirst().orElseThrow(() -> new TournamentException(FORBIDDEN));
    }

    private static List<TournamentChallenge> lockedChallenges(TournamentRepository.Transaction tx) {
        return tx.challenges(1).stream().filter(c -> c.status() == TournamentChallenge.Status.PENDING
                || c.status() == TournamentChallenge.Status.ACCEPTED || c.status() == TournamentChallenge.Status.ACTIVE).toList();
    }

    private static boolean involved(List<TournamentChallenge> challenges, String participantId) {
        return challenges.stream().anyMatch(c -> c.challengerParticipantId().equals(participantId)
                || c.challengedParticipantId().equals(participantId));
    }

    private static RoundParticipant roundParticipantView(TournamentRepository.Transaction tx,
                                                           TournamentRoundParticipant participant,
                                                           List<TournamentChallenge> challenges) {
        TournamentRegistration registration = tx.registrationById(participant.registrationId())
                .orElseThrow(() -> new TournamentException(NOT_FOUND));
        List<TournamentChallenge.Status> participantChallenges = challenges.stream()
                .filter(c -> c.challengerParticipantId().equals(participant.registrationId())
                        || c.challengedParticipantId().equals(participant.registrationId()))
                .map(TournamentChallenge::status).toList();
        ParticipantActivityState activity = participantChallenges.stream()
                .anyMatch(status -> status == TournamentChallenge.Status.ACCEPTED
                        || status == TournamentChallenge.Status.ACTIVE)
                ? ParticipantActivityState.MATCH_ACTIVE
                : participantChallenges.contains(TournamentChallenge.Status.PENDING)
                ? ParticipantActivityState.CHALLENGE_PENDING
                : ParticipantActivityState.valueOf(participant.status().name());
        return new RoundParticipant(registration.id(), registration.participantNumber(), registration.displayName(),
                participant.wins(), participant.status(), activity);
    }

    private ChallengeView challengeView(TournamentRepository.Transaction tx, TournamentChallenge challenge) {
        String publicGameId = publicGameId(challenge);
        return new ChallengeView(challenge.challengeId(), challenge.challengerParticipantId(),
                challenge.challengedParticipantId(), challenge.createdAt(), challenge.expiresAt(),
                challenge.respondedAt(), challenge.status(), publicGameId);
    }

    private ChallengeView challengeView(TournamentChallenge challenge) {
        return new ChallengeView(challenge.challengeId(), challenge.challengerParticipantId(),
                challenge.challengedParticipantId(), challenge.createdAt(), challenge.expiresAt(),
                challenge.respondedAt(), challenge.status(), publicGameId(challenge));
    }

    private String publicGameId(TournamentChallenge challenge) {
        if (challenge.gameId() != null) {
            GameRepository.TournamentGameIdentity identity = games.findTournamentGameIdentityByPersistedId(challenge.gameId());
            return identity == null ? null : identity.publicGameId();
        }
        GameRepository.TournamentGame pending = games.findTournamentGameByChallengeId(UUID.fromString(challenge.challengeId()));
        return pending == null ? null : pending.identity().publicGameId();
    }

    private ChallengeSummary challengeSummary(TournamentRepository.Transaction tx,
                                              TournamentChallenge challenge, String otherId) {
        TournamentRegistration other = tx.registrationById(otherId)
                .orElseThrow(() -> new TournamentException(NOT_FOUND));
        return new ChallengeSummary(challenge.challengeId(), other.id(), other.participantNumber(),
                other.displayName(), challenge.createdAt(), challenge.expiresAt(), challenge.status(),
                publicGameId(challenge));
    }

    private static String otherParticipant(TournamentChallenge challenge, String participantId) {
        return challenge.challengerParticipantId().equals(participantId)
                ? challenge.challengedParticipantId() : challenge.challengerParticipantId();
    }

    private enum ChallengeAction { ACCEPT, DECLINE, CANCEL }
    private record ChallengeOutcome(TournamentChallenge challenge, TournamentException.Code error) { }

    public Created create(String title, int capacity, ApprovalMode mode) {
        return create(title, capacity, mode, TournamentRules.defaults());
    }

    public Created create(String title, int capacity, ApprovalMode mode, TournamentRules rules) {
        String cleanTitle = Objects.requireNonNullElse(title, "").trim();
        if (cleanTitle.isEmpty() || cleanTitle.length() > 80 || capacity < 2 || capacity > 128 || mode == null || rules == null)
            throw new TournamentException(INVALID_REQUEST);
        String id = UUID.randomUUID().toString();
        String organizerToken = newToken();
        Tournament tournament = new Tournament(id, cleanTitle, capacity, mode,
                TournamentStatus.RECRUITING, false, hash(organizerToken), clock.instant(), 0, rules);
        repository.transact(id, tx -> {
            tx.saveTournament(tournament);
            appendEvent(tx, id, "TOURNAMENT_CREATED", "ORGANIZER", "creator", "TOURNAMENT", id,
                    null, TournamentStatus.RECRUITING.name(), "CREATED");
            return null;
        });
        // Returned creation shape contains no persisted hashes or participant data.
        return new Created(id, cleanTitle, capacity, TournamentStatus.RECRUITING, mode, organizerToken);
    }

    public PublicTournament publicTournament(String tournamentId) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            List<TournamentRegistration> rows = tx.registrations();
            return new PublicTournament(tournament.id(), tournament.title(), tournament.capacity(),
                    count(rows, RegistrationStatus.CONFIRMED), count(rows, RegistrationStatus.PENDING),
                    tournament.status(), tournament.approvalMode(), isManuallyClosed(tournament), tournament.rules());
        });
    }

    public ApplicationReceipt apply(String tournamentId, String displayName, String idempotencyKey) {
        String cleanName = normalizedDisplayName(displayName);
        validateCapabilityKey(idempotencyKey);
        String keyHash = hash(idempotencyKey);
        String requestHash = hash("apply\u0000" + cleanName);
        ApplyOutcome outcome = repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            var prior = tx.idempotencyByKeyHash(keyHash);
            if (prior.isPresent()) {
                TournamentIdempotency entry = prior.get();
                if (!constantTimeEquals(entry.requestHash(), requestHash))
                    return ApplyOutcome.error(IDEMPOTENCY_KEY_REUSED);
                TournamentRegistration existing = tx.registrationById(entry.registrationId())
                        .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
                return ApplyOutcome.success(new ApplicationReceipt(existing.id(), existing.participantNumber(),
                        existing.status(), idempotencyKey, true));
            }
            if (tournament.status() == TournamentStatus.CANCELLED)
                return ApplyOutcome.error(TOURNAMENT_CANCELLED);
            if (tournament.status() == TournamentStatus.COMPLETED)
                return ApplyOutcome.error(INVALID_TRANSITION);
            if (tournament.status() == TournamentStatus.REGISTRATION_CLOSED) {
                if (!tournament.manuallyClosed() && reserved(tx.registrations()) >= tournament.capacity())
                    return ApplyOutcome.error(TOURNAMENT_FULL);
                return ApplyOutcome.error(REGISTRATION_CLOSED);
            }
            List<TournamentRegistration> rows = tx.registrations();
            if (reserved(rows) >= tournament.capacity()) {
                tx.saveTournament(tournament.withState(TournamentStatus.REGISTRATION_CLOSED, false));
                return ApplyOutcome.error(TOURNAMENT_FULL);
            }

            String participantToken = idempotencyKey;
            RegistrationStatus status = tournament.approvalMode() == ApprovalMode.IMMEDIATE
                    ? RegistrationStatus.CONFIRMED : RegistrationStatus.PENDING;
            int participantNumber = rows.stream().mapToInt(TournamentRegistration::participantNumber).max().orElse(0) + 1;
            TournamentRegistration registration = new TournamentRegistration(UUID.randomUUID().toString(),
                    tournamentId, participantNumber, cleanName, hash(participantToken),
                    status, clock.instant(), null, null);
            tx.saveRegistration(registration);
            tx.saveIdempotency(new TournamentIdempotency(keyHash, requestHash, registration.id(), "registration"));
            appendEvent(tx, tournamentId, "REGISTRATION_APPLIED", "PARTICIPANT", registration.id(),
                    "REGISTRATION", registration.id(), null, status.name(), "NEW_APPLICATION");
            if (reserved(rows) + 1 == tournament.capacity())
            {
                tx.saveTournament(tournament.withState(TournamentStatus.REGISTRATION_CLOSED, false));
                appendEvent(tx, tournamentId, "REGISTRATION_AUTO_CLOSED", "SYSTEM", "capacity",
                        "TOURNAMENT", tournamentId, TournamentStatus.RECRUITING.name(),
                        TournamentStatus.REGISTRATION_CLOSED.name(), "CAPACITY_REACHED");
            }
            return ApplyOutcome.success(new ApplicationReceipt(registration.id(), participantNumber, status, participantToken, false));
        });
        if (outcome.error != null) throw new TournamentException(outcome.error);
        return outcome.receipt;
    }

    public List<PublicRegistration> organizerRegistrations(String tournamentId, String organizerToken) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, organizerToken);
            return tx.registrations().stream().map(TournamentService::publicRegistration).toList();
        });
    }

    public PublicRegistration myRegistration(String tournamentId, String participantToken) {
        String tokenHash = hashRequiredSecret(participantToken);
        return repository.transact(tournamentId, tx -> {
            requireTournament(tx);
            return tx.registrations().stream()
                    .filter(r -> MessageDigest.isEqual(r.participantTokenHash().getBytes(StandardCharsets.US_ASCII), tokenHash.getBytes(StandardCharsets.US_ASCII)))
                    .findFirst().map(TournamentService::publicRegistration)
                    .orElseThrow(() -> new TournamentException(FORBIDDEN));
        });
    }

    public PublicRegistration approve(String tournamentId, String registrationId, String organizerToken) {
        return setOrganizerStatus(tournamentId, registrationId, organizerToken, RegistrationStatus.CONFIRMED, null);
    }

    public PublicRegistration reject(String tournamentId, String registrationId, String organizerToken, String reason) {
        String cleanReason = reason == null ? null : reason.trim();
        if (cleanReason != null && cleanReason.length() > 200) throw new TournamentException(INVALID_REQUEST);
        return setOrganizerStatus(tournamentId, registrationId, organizerToken, RegistrationStatus.REJECTED, cleanReason);
    }

    private PublicRegistration setOrganizerStatus(String tournamentId, String registrationId, String organizerToken,
                                                   RegistrationStatus next, String reason) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, organizerToken);
            requireBeforeBracketLock(tournament);
            TournamentRegistration row = tx.registrationById(registrationId).orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (row.status() != RegistrationStatus.PENDING) throw new TournamentException(INVALID_TRANSITION);
            if (next == RegistrationStatus.CONFIRMED && reserved(tx.registrations()) > tournament.capacity())
                throw new TournamentException(TOURNAMENT_FULL);
            TournamentRegistration changed = row.withStatus(next, reason);
            tx.saveRegistration(changed);
            String auditReason = next == RegistrationStatus.CONFIRMED ? "APPROVED_BY_ORGANIZER"
                    : reason == null || reason.isBlank() ? "REJECTED_BY_ORGANIZER" : reason;
            appendEvent(tx, tournamentId, next == RegistrationStatus.CONFIRMED ? "REGISTRATION_APPROVED" : "REGISTRATION_REJECTED",
                    "ORGANIZER", "organizer", "REGISTRATION", row.id(), row.status().name(), next.name(), auditReason);
            reopenIfVacant(tx, tournament);
            return publicRegistration(changed);
        });
    }

    public PublicRegistration withdraw(String tournamentId, String participantToken) {
        String tokenHash = hashRequiredSecret(participantToken);
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            requireBeforeBracketLock(tournament);
            TournamentRegistration row = tx.registrations().stream()
                    .filter(r -> constantTimeEquals(r.participantTokenHash(), tokenHash))
                    .findFirst().orElseThrow(() -> new TournamentException(FORBIDDEN));
            if (row.status() != RegistrationStatus.PENDING && row.status() != RegistrationStatus.CONFIRMED)
                throw new TournamentException(INVALID_TRANSITION);
            TournamentRegistration changed = row.withStatus(RegistrationStatus.WITHDRAWN, null);
            tx.saveRegistration(changed);
            appendEvent(tx, tournamentId, "REGISTRATION_WITHDRAWN", "PARTICIPANT", row.id(),
                    "REGISTRATION", row.id(), row.status().name(), RegistrationStatus.WITHDRAWN.name(),
                    "WITHDRAWN_BY_PARTICIPANT");
            reopenIfVacant(tx, tournament);
            return publicRegistration(changed);
        });
    }

    /** Organizer removal is allowed only while recruitment is open or closed, before bracket lock. */
    public PublicRegistration removeRegistration(String tournamentId, String registrationId,
                                                 String organizerToken, String reason) {
        String cleanReason = requiredReason(reason);
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, organizerToken);
            requireBeforeBracketLock(tournament);
            TournamentRegistration row = tx.registrationById(registrationId)
                    .orElseThrow(() -> new TournamentException(NOT_FOUND));
            if (row.status() != RegistrationStatus.PENDING && row.status() != RegistrationStatus.CONFIRMED)
                throw new TournamentException(INVALID_TRANSITION);

            TournamentRegistration removed = row.withStatus(RegistrationStatus.WITHDRAWN, null);
            tx.saveRegistration(removed);
            appendEvent(tx, tournamentId, "REGISTRATION_REMOVED_BY_ORGANIZER", "ORGANIZER", "organizer",
                    "REGISTRATION", row.id(), row.status().name(), RegistrationStatus.WITHDRAWN.name(), cleanReason);
            reopenIfVacant(tx, tournament);
            return publicRegistration(removed);
        });
    }

    /** A manually closed recruitment can be reopened only when at least one seat is available. */
    public PublicTournament reopenRegistration(String tournamentId, String organizerToken) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, organizerToken);
            if (tournament.status() != TournamentStatus.REGISTRATION_CLOSED || !tournament.manuallyClosed())
                throw new TournamentException(INVALID_TRANSITION);
            if (reserved(tx.registrations()) >= tournament.capacity())
                throw new TournamentException(TOURNAMENT_FULL);

            Tournament reopened = tournament.withState(TournamentStatus.RECRUITING, false);
            tx.saveTournament(reopened);
            appendEvent(tx, tournamentId, "REGISTRATION_REOPENED", "ORGANIZER", "organizer",
                    "TOURNAMENT", tournamentId, tournament.status().name(), reopened.status().name(),
                    "MANUAL_REOPEN");
            return publicView(reopened, tx.registrations());
        });
    }

    /** Cancel recruitment before bracket lock; the reason is retained in the audit log. */
    public PublicTournament cancel(String tournamentId, String organizerToken, String reason) {
        String cleanReason = requiredReason(reason);
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, organizerToken);
            requireBeforeBracketLock(tournament);

            Tournament cancelled = tournament.withState(TournamentStatus.CANCELLED, false);
            tx.saveTournament(cancelled);
            appendEvent(tx, tournamentId, "TOURNAMENT_CANCELLED", "ORGANIZER", "organizer",
                    "TOURNAMENT", tournamentId, tournament.status().name(), cancelled.status().name(), cleanReason);
            return publicView(cancelled, tx.registrations());
        });
    }

    /** Reapplication creates a new registration and capability; retries use the newly supplied key. */
    public ApplicationReceipt reapply(String tournamentId, String previousParticipantToken,
                                      String displayName, String newIdempotencyKey) {
        validateCapabilityKey(newIdempotencyKey);
        String tokenHash = hashRequiredSecret(previousParticipantToken);
        String cleanName = normalizedDisplayName(displayName);
        ApplyOutcome outcome = repository.transact(tournamentId, tx -> {
            TournamentRegistration previous = tx.registrations().stream()
                    .filter(r -> constantTimeEquals(r.participantTokenHash(), tokenHash))
                    .findFirst().orElseThrow(() -> new TournamentException(FORBIDDEN));
            String requestHash = hash("reapply\u0000" + previous.id() + "\u0000" + cleanName);
            String keyHash = hash(newIdempotencyKey);
            var prior = tx.idempotencyByKeyHash(keyHash);
            if (prior.isPresent()) {
                TournamentIdempotency entry = prior.get();
                if (!constantTimeEquals(entry.requestHash(), requestHash))
                    throw new TournamentException(IDEMPOTENCY_KEY_REUSED);
                TournamentRegistration replayed = tx.registrationById(entry.registrationId())
                        .orElseThrow(() -> new TournamentException(INVALID_TRANSITION));
                return ApplyOutcome.success(new ApplicationReceipt(replayed.id(), replayed.participantNumber(),
                        replayed.status(), newIdempotencyKey, true));
            }
            Tournament tournament = requireTournament(tx);
            if (previous.status() != RegistrationStatus.REJECTED && previous.status() != RegistrationStatus.WITHDRAWN)
                throw new TournamentException(INVALID_TRANSITION);
            if (tournament.status() == TournamentStatus.CANCELLED) throw new TournamentException(TOURNAMENT_CANCELLED);
            if (tournament.status() == TournamentStatus.COMPLETED)
                throw new TournamentException(INVALID_TRANSITION);
            if (tournament.status() == TournamentStatus.REGISTRATION_CLOSED) {
                if (!tournament.manuallyClosed() && reserved(tx.registrations()) >= tournament.capacity())
                    return ApplyOutcome.error(TOURNAMENT_FULL);
                throw new TournamentException(REGISTRATION_CLOSED);
            }
            if (reserved(tx.registrations()) >= tournament.capacity()) {
                tx.saveTournament(tournament.withState(TournamentStatus.REGISTRATION_CLOSED, false));
                return ApplyOutcome.error(TOURNAMENT_FULL);
            }
            RegistrationStatus next = tournament.approvalMode() == ApprovalMode.IMMEDIATE
                    ? RegistrationStatus.CONFIRMED : RegistrationStatus.PENDING;
            int participantNumber = tx.registrations().stream().mapToInt(TournamentRegistration::participantNumber).max().orElse(0) + 1;
            String registrationId = UUID.randomUUID().toString();
            TournamentRegistration registration = new TournamentRegistration(registrationId, tournamentId,
                    participantNumber, cleanName, hash(newIdempotencyKey), next, clock.instant(), null, null);
            TournamentRegistration superseded = previous.supersededBy(registrationId);
            tx.saveRegistration(superseded);
            tx.saveRegistration(registration);
            tx.saveIdempotency(new TournamentIdempotency(keyHash, requestHash, registration.id(), "registration"));
            appendEvent(tx, tournamentId, "REGISTRATION_SUPERSEDED", "PARTICIPANT", previous.id(),
                    "REGISTRATION", previous.id(), previous.status().name(), RegistrationStatus.SUPERSEDED.name(),
                    "REPLACED_BY:" + registrationId);
            appendEvent(tx, tournamentId, "REGISTRATION_REAPPLIED", "PARTICIPANT", previous.id(),
                    "REGISTRATION", registration.id(), null, next.name(), "NEW_PARTICIPANT:" + participantNumber);
            if (reserved(tx.registrations()) == tournament.capacity())
            {
                tx.saveTournament(tournament.withState(TournamentStatus.REGISTRATION_CLOSED, false));
                appendEvent(tx, tournamentId, "REGISTRATION_AUTO_CLOSED", "SYSTEM", "capacity",
                        "TOURNAMENT", tournamentId, TournamentStatus.RECRUITING.name(),
                        TournamentStatus.REGISTRATION_CLOSED.name(), "CAPACITY_REACHED");
            }
            return ApplyOutcome.success(new ApplicationReceipt(registration.id(), participantNumber,
                    next, newIdempotencyKey, false));
        });
        if (outcome.error != null) throw new TournamentException(outcome.error);
        return outcome.receipt;
    }

    public PublicTournament closeRegistration(String tournamentId, String organizerToken) {
        return repository.transact(tournamentId, tx -> {
            Tournament tournament = requireTournament(tx);
            authorizeOrganizer(tournament, organizerToken);
            if (tournament.status() != TournamentStatus.RECRUITING)
                throw new TournamentException(INVALID_TRANSITION);
            Tournament closed = tournament.withState(TournamentStatus.REGISTRATION_CLOSED, true);
            tx.saveTournament(closed);
            appendEvent(tx, tournamentId, "REGISTRATION_MANUALLY_CLOSED", "ORGANIZER", "organizer",
                    "TOURNAMENT", tournamentId, tournament.status().name(), closed.status().name(), "MANUAL_CLOSE");
            return publicView(closed, tx.registrations());
        });
    }

    private void reopenIfVacant(TournamentRepository.Transaction tx, Tournament tournament) {
        if (tournament.status() == TournamentStatus.REGISTRATION_CLOSED && !tournament.manuallyClosed()
                && reserved(tx.registrations()) < tournament.capacity()) {
            tx.saveTournament(tournament.withState(TournamentStatus.RECRUITING, false));
            appendEvent(tx, tournament.id(), "REGISTRATION_REOPENED", "SYSTEM", "seat-release",
                    "TOURNAMENT", tournament.id(), TournamentStatus.REGISTRATION_CLOSED.name(),
                    TournamentStatus.RECRUITING.name(), "CAPACITY_AVAILABLE");
        }
    }

    private void appendEvent(TournamentRepository.Transaction tx, String tournamentId, String action,
                             String actorType, String actorId, String entityType, String entityId,
                             String stateBefore, String stateAfter, String reason) {
        tx.appendEvent(new TournamentEvent(UUID.randomUUID().toString(), tournamentId, clock.instant(),
                action, actorType, actorId, entityType, entityId, stateBefore, stateAfter, reason));
    }

    private static PublicTournament publicView(Tournament tournament, List<TournamentRegistration> rows) {
        return new PublicTournament(tournament.id(), tournament.title(), tournament.capacity(),
                count(rows, RegistrationStatus.CONFIRMED), count(rows, RegistrationStatus.PENDING),
                tournament.status(), tournament.approvalMode(), isManuallyClosed(tournament), tournament.rules());
    }

    private static boolean isManuallyClosed(Tournament tournament) {
        return tournament.status() == TournamentStatus.REGISTRATION_CLOSED && tournament.manuallyClosed();
    }

    private static void requireBeforeBracketLock(Tournament tournament) {
        if (tournament.status() != TournamentStatus.RECRUITING
                && tournament.status() != TournamentStatus.REGISTRATION_CLOSED)
            throw new TournamentException(INVALID_TRANSITION);
    }

    private static String requiredReason(String reason) {
        String clean = reason == null ? "" : reason.trim();
        if (clean.isEmpty() || clean.codePointCount(0, clean.length()) > 200)
            throw new TournamentException(INVALID_REQUEST);
        return clean;
    }

    private static PublicRegistration publicRegistration(TournamentRegistration row) {
        return new PublicRegistration(row.id(), row.participantNumber(), row.displayName(), row.status(), row.appliedAt(), row.rejectionReason());
    }

    private static int count(List<TournamentRegistration> rows, RegistrationStatus status) {
        return (int) rows.stream().filter(row -> row.status() == status).count();
    }

    private static int reserved(List<TournamentRegistration> rows) {
        return count(rows, RegistrationStatus.PENDING) + count(rows, RegistrationStatus.CONFIRMED);
    }

    private static String normalizedDisplayName(String input) {
        if (input == null) throw new TournamentException(INVALID_REQUEST);
        String nfc = Normalizer.normalize(input.strip().replaceAll("(?U)\\s+", " "), Normalizer.Form.NFC);
        if (nfc.isEmpty() || nfc.codePointCount(0, nfc.length()) > 20
                || nfc.codePoints().anyMatch(Character::isISOControl))
            throw new TournamentException(INVALID_REQUEST);
        return nfc;
    }

    private static Tournament requireTournament(TournamentRepository.Transaction tx) {
        return tx.tournament().orElseThrow(() -> new TournamentException(NOT_FOUND));
    }

    private static void authorizeOrganizer(Tournament tournament, String token) {
        if (!constantTimeEquals(tournament.organizerTokenHash(), hashRequiredSecret(token)))
            throw new TournamentException(FORBIDDEN);
    }

    private static String hashRequiredSecret(String secret) {
        if (secret == null || secret.isBlank() || secret.length() > 512) throw new TournamentException(FORBIDDEN);
        return hash(secret);
    }

    private static void validateCapabilityKey(String key) {
        if (key == null || key.length() != 43) throw new TournamentException(INVALID_REQUEST);
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(key);
            if (decoded.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(key))
                throw new TournamentException(INVALID_REQUEST);
        } catch (IllegalArgumentException invalidEncoding) {
            throw new TournamentException(INVALID_REQUEST);
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String newToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record ApplyOutcome(ApplicationReceipt receipt, TournamentException.Code error) {
        static ApplyOutcome success(ApplicationReceipt receipt) { return new ApplyOutcome(receipt, null); }
        static ApplyOutcome error(TournamentException.Code error) { return new ApplyOutcome(null, error); }
    }
}
