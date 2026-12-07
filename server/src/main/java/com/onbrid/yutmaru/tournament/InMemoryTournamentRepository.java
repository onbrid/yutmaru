package com.onbrid.yutmaru.tournament;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Single-process, synchronized implementation; DB implementations must provide equivalent atomicity. */
public final class InMemoryTournamentRepository implements TournamentRepository {
    private final Map<String, Tournament> tournaments = new HashMap<>();
    private final Map<String, Map<String, TournamentRegistration>> registrations = new HashMap<>();
    private final Map<String, Map<String, TournamentIdempotency>> idempotency = new HashMap<>();
    private final Map<String, List<TournamentEvent>> events = new HashMap<>();
    private final Map<String, Map<Integer, TournamentRound>> rounds = new HashMap<>();
    private final Map<String, Map<String, TournamentRoundParticipant>> roundParticipants = new HashMap<>();
    private final Map<String, Map<String, TournamentChallenge>> challenges = new HashMap<>();
    private final Map<String, Map<String, TournamentMatchGame>> matchGames = new HashMap<>();
    private final Map<String, Map<String, TournamentBracketMatch>> bracketMatches = new HashMap<>();
    private final Map<String, Map<String, TournamentFinalStanding>> finalStandings = new HashMap<>();

    @Override
    public synchronized <T> T transact(String id, Function<Transaction, T> work) {
        Tournament originalTournament = tournaments.get(id);
        Map<String, TournamentRegistration> originalRows = registrations.get(id);
        Map<String, TournamentRegistration> workingRows = originalRows == null
                ? new HashMap<>() : new HashMap<>(originalRows);
        Map<String, TournamentIdempotency> workingIdempotency = idempotency.containsKey(id)
                ? new HashMap<>(idempotency.get(id)) : new HashMap<>();
        List<TournamentEvent> workingEvents = events.containsKey(id)
                ? new ArrayList<>(events.get(id)) : new ArrayList<>();
        Map<Integer, TournamentRound> workingRounds = new HashMap<>(rounds.getOrDefault(id, Map.of()));
        Map<String, TournamentRoundParticipant> workingRoundParticipants = new HashMap<>(roundParticipants.getOrDefault(id, Map.of()));
        Map<String, TournamentChallenge> workingChallenges = new HashMap<>(challenges.getOrDefault(id, Map.of()));
        Map<String, TournamentMatchGame> workingMatchGames = new HashMap<>(matchGames.getOrDefault(id, Map.of()));
        Map<String, TournamentBracketMatch> workingBracketMatches = new HashMap<>(bracketMatches.getOrDefault(id, Map.of()));
        Map<String, TournamentFinalStanding> workingFinalStandings = new HashMap<>(finalStandings.getOrDefault(id, Map.of()));
        Tx tx = new Tx(id, originalTournament, workingRows, workingIdempotency, workingEvents,
                workingRounds, workingRoundParticipants, workingChallenges, workingMatchGames, matchGames,
                workingBracketMatches, bracketMatches, workingFinalStandings);
        T result = work.apply(tx);
        if (tx.tournament != null) tournaments.put(id, tx.tournament);
        if (tx.rowsTouched) registrations.put(id, workingRows);
        if (tx.idempotencyTouched) idempotency.put(id, workingIdempotency);
        if (tx.eventsTouched) events.put(id, workingEvents);
        if (tx.roundsTouched) rounds.put(id, workingRounds);
        if (tx.roundParticipantsTouched) roundParticipants.put(id, workingRoundParticipants);
        if (tx.challengesTouched) challenges.put(id, workingChallenges);
        if (tx.matchGamesTouched) matchGames.put(id, workingMatchGames);
        if (tx.bracketMatchesTouched) bracketMatches.put(id, workingBracketMatches);
        if (tx.finalStandingsTouched) finalStandings.put(id, workingFinalStandings);
        return result;
    }

    private static final class Tx implements Transaction {
        private Tournament tournament;
        private final String tournamentId;
        private final Map<String, TournamentRegistration> rows;
        private final Map<String, TournamentIdempotency> idempotency;
        private final List<TournamentEvent> events;
        private final Map<Integer, TournamentRound> rounds;
        private final Map<String, TournamentRoundParticipant> roundParticipants;
        private final Map<String, TournamentChallenge> challenges;
        private final Map<String, TournamentMatchGame> matchGames;
        private final Map<String, Map<String, TournamentMatchGame>> allMatchGames;
        private final Map<String, TournamentBracketMatch> bracketMatches;
        private final Map<String, Map<String, TournamentBracketMatch>> allBracketMatches;
        private final Map<String, TournamentFinalStanding> finalStandings;
        private boolean rowsTouched;
        private boolean idempotencyTouched;
        private boolean eventsTouched;
        private boolean roundsTouched;
        private boolean roundParticipantsTouched;
        private boolean challengesTouched;
        private boolean matchGamesTouched;
        private boolean bracketMatchesTouched;
        private boolean finalStandingsTouched;

        private Tx(String tournamentId, Tournament tournament, Map<String, TournamentRegistration> rows,
                   Map<String, TournamentIdempotency> idempotency, List<TournamentEvent> events,
                   Map<Integer, TournamentRound> rounds,
                   Map<String, TournamentRoundParticipant> roundParticipants,
                   Map<String, TournamentChallenge> challenges, Map<String, TournamentMatchGame> matchGames,
                   Map<String, Map<String, TournamentMatchGame>> allMatchGames,
                   Map<String, TournamentBracketMatch> bracketMatches,
                   Map<String, Map<String, TournamentBracketMatch>> allBracketMatches,
                   Map<String, TournamentFinalStanding> finalStandings) {
            this.tournamentId = tournamentId;
            this.tournament = tournament;
            this.rows = rows;
            this.idempotency = idempotency;
            this.events = events;
            this.rounds = rounds;
            this.roundParticipants = roundParticipants;
            this.challenges = challenges;
            this.matchGames = matchGames;
            this.allMatchGames = allMatchGames;
            this.bracketMatches = bracketMatches;
            this.allBracketMatches = allBracketMatches;
            this.finalStandings = finalStandings;
        }

        @Override public Optional<Tournament> tournament() { return Optional.ofNullable(tournament); }
        @Override public void saveTournament(Tournament value) {
            if (!tournamentId.equals(value.id()))
                throw new IllegalArgumentException("entity belongs to another tournament");
            tournament = value;
        }
        @Override public List<TournamentRegistration> registrations() { return List.copyOf(rows.values()); }
        @Override public Optional<TournamentRegistration> registrationById(String registrationId) {
            return Optional.ofNullable(rows.get(registrationId));
        }
        @Override public Optional<TournamentIdempotency> idempotencyByKeyHash(String hash) { return Optional.ofNullable(idempotency.get(hash)); }
        @Override public void saveIdempotency(TournamentIdempotency entry) {
            idempotency.put(entry.keyHash(), entry);
            idempotencyTouched = true;
        }
        @Override public void saveRegistration(TournamentRegistration registration) {
            rows.put(registration.id(), registration);
            rowsTouched = true;
        }
        @Override public List<TournamentEvent> tournamentEvents() { return List.copyOf(events); }
        @Override public void appendEvent(TournamentEvent event) {
            events.add(event);
            eventsTouched = true;
        }

        @Override public Optional<TournamentRound> round(int roundNo) { return Optional.ofNullable(rounds.get(roundNo)); }
        @Override public List<TournamentRound> rounds() {
            return rounds.values().stream().sorted(java.util.Comparator.comparingInt(TournamentRound::roundNo)).toList();
        }
        @Override public void saveRound(TournamentRound round) {
            requireTournament(round.tournamentId());
            rounds.put(round.roundNo(), round);
            roundsTouched = true;
        }
        @Override public List<TournamentRoundParticipant> roundParticipants(int roundNo) {
            return roundParticipants.values().stream().filter(row -> row.roundNo() == roundNo).toList();
        }
        @Override public Optional<TournamentRoundParticipant> roundParticipant(int roundNo, String registrationId) {
            return Optional.ofNullable(roundParticipants.get(participantKey(roundNo, registrationId)));
        }
        @Override public void saveRoundParticipant(TournamentRoundParticipant participant) {
            requireTournament(participant.tournamentId());
            if (!rounds.containsKey(participant.roundNo())) throw new IllegalArgumentException("round does not exist");
            TournamentRegistration registration = rows.get(participant.registrationId());
            if (registration == null || !tournamentId.equals(registration.tournamentId())
                    || registration.status() != RegistrationStatus.CONFIRMED)
                throw new IllegalArgumentException("round participant must be a confirmed registration");
            roundParticipants.put(participantKey(participant.roundNo(), participant.registrationId()), participant);
            roundParticipantsTouched = true;
        }
        @Override public Optional<TournamentChallenge> challenge(String challengeId) {
            return Optional.ofNullable(challenges.get(challengeId));
        }
        @Override public List<TournamentChallenge> challenges(int roundNo) {
            if (roundNo != 1) return List.of();
            return challenges.values().stream().toList();
        }
        @Override public void saveChallenge(TournamentChallenge challenge) {
            requireTournament(challenge.tournamentId());
            if (!rounds.containsKey(1)) throw new IllegalArgumentException("round 1 does not exist");
            if (!roundParticipants.containsKey(participantKey(1, challenge.challengerParticipantId()))
                    || !roundParticipants.containsKey(participantKey(1, challenge.challengedParticipantId())))
                throw new IllegalArgumentException("challenge participants must belong to round 1");
            challenges.put(challenge.challengeId(), challenge);
            challengesTouched = true;
        }
        @Override public Optional<TournamentMatchGame> matchGameByChallengeId(String challengeId) {
            return Optional.ofNullable(matchGames.get(challengeId));
        }
        @Override public Optional<TournamentMatchGame> matchGameByGameId(long gameId) {
            TournamentMatchGame current = matchGames.values().stream()
                    .filter(row -> row.gameId() == gameId).findFirst().orElse(null);
            if (current != null) return Optional.of(current);
            return allMatchGames.values().stream()
                    .filter(aggregate -> aggregate != matchGames)
                    .flatMap(aggregate -> aggregate.values().stream())
                    .filter(row -> row.gameId() == gameId).findFirst();
        }
        @Override public void saveMatchGame(TournamentMatchGame result) {
            requireTournament(result.tournamentId());
            if (result.roundNo() != 1 || challenges.get(result.challengeId()) == null
                    || !roundParticipants.containsKey(participantKey(1, result.winnerRegistrationId()))
                    || !roundParticipants.containsKey(participantKey(1, result.loserRegistrationId())))
                throw new IllegalArgumentException("result must belong to an existing round-one challenge");
            if (matchGameByGameId(result.gameId()).filter(existing -> !existing.challengeId().equals(result.challengeId())).isPresent())
                throw new IllegalStateException("game already has a tournament result");
            if (matchGames.values().stream().anyMatch(existing -> existing.publicGameId().equals(result.publicGameId())
                    && !existing.challengeId().equals(result.challengeId())))
                throw new IllegalStateException("public game already has a tournament result");
            TournamentMatchGame previous = matchGames.putIfAbsent(result.challengeId(), result);
            if (previous != null && !previous.equals(result))
                throw new IllegalStateException("challenge result is immutable");
            matchGamesTouched = true;
        }
        @Override public Optional<TournamentBracketMatch> bracketMatch(int roundNo, String matchId) {
            TournamentBracketMatch match = bracketMatches.get(matchId);
            return match != null && match.roundNo() == roundNo ? Optional.of(match) : Optional.empty();
        }
        @Override public List<TournamentBracketMatch> bracketMatches(int roundNo) {
            return bracketMatches.values().stream().filter(match -> match.roundNo() == roundNo)
                    .sorted(java.util.Comparator.comparingInt(TournamentBracketMatch::matchOrder)).toList();
        }
        @Override public void saveBracketMatch(TournamentBracketMatch match) {
            requireTournament(match.tournamentId());
            validateBracketMatchSlots(match);
            if (allBracketMatches.entrySet().stream().anyMatch(entry -> !entry.getKey().equals(tournamentId)
                    && entry.getValue().containsKey(match.id())))
                throw new IllegalStateException("bracket match id already belongs to another tournament");
            if (!rounds.containsKey(match.roundNo())) throw new IllegalArgumentException("round does not exist");
            for (String registrationId : new String[] { match.participantARegistrationId(), match.participantBRegistrationId() }) {
                if (registrationId == null) continue;
                if (!roundParticipants.containsKey(participantKey(match.roundNo(), registrationId)))
                    throw new IllegalArgumentException("bracket participants must belong to the round");
            }
            TournamentBracketMatch previous = bracketMatches.get(match.id());
            if (previous != null && (!previous.tournamentId().equals(match.tournamentId())
                    || previous.roundNo() != match.roundNo() || previous.matchOrder() != match.matchOrder()
                    || !java.util.Objects.equals(previous.participantARegistrationId(), match.participantARegistrationId())
                    || !java.util.Objects.equals(previous.participantBRegistrationId(), match.participantBRegistrationId())))
                throw new IllegalStateException("bracket match identity and slots are immutable");
            if (bracketMatches.values().stream().anyMatch(existing -> !existing.id().equals(match.id())
                    && existing.roundNo() == match.roundNo() && (existing.matchOrder() == match.matchOrder()
                    || (match.participantARegistrationId() != null && existing.containsParticipant(match.participantARegistrationId()))
                    || (match.participantBRegistrationId() != null && existing.containsParticipant(match.participantBRegistrationId())))))
                throw new IllegalStateException("duplicate bracket order or participant slot");
            bracketMatches.put(match.id(), match);
            bracketMatchesTouched = true;
        }
        @Override public List<TournamentFinalStanding> finalStandings() {
            return finalStandings.values().stream()
                    .sorted(java.util.Comparator.comparing(TournamentFinalStanding::registrationId)).toList();
        }
        @Override public Optional<TournamentFinalStanding> finalStanding(String registrationId) {
            return Optional.ofNullable(finalStandings.get(registrationId));
        }
        @Override public void saveFinalStanding(TournamentFinalStanding standing) {
            requireTournament(standing.tournamentId());
            TournamentRegistration registration = rows.get(standing.registrationId());
            if (registration == null || registration.status() != RegistrationStatus.CONFIRMED)
                throw new IllegalArgumentException("standing must belong to a confirmed registration");
            TournamentRoundParticipant roundOne = roundParticipants.get(participantKey(1, standing.registrationId()));
            if (roundOne == null || roundOne.wins() != standing.roundOneWins())
                throw new IllegalArgumentException("standing round-one wins must match the persisted round-one participant");
            TournamentRoundParticipant.Status expectedRoundOneStatus = standing.finalRank() != null
                    || standing.eliminationRoundNo() != null && standing.eliminationRoundNo() > 1
                    ? TournamentRoundParticipant.Status.QUALIFIED
                    : TournamentRoundParticipant.Status.ELIMINATED;
            if (roundOne.status() != expectedRoundOneStatus)
                throw new IllegalArgumentException("standing must match the round-one participant state");
            if (standing.eliminationRoundNo() != null && standing.eliminationRoundNo() > 1) {
                TournamentBracketMatch match = bracketMatches.get(standing.eliminationMatchId());
                if (match == null || match.roundNo() != standing.eliminationRoundNo()
                        || match.status() != TournamentBracketMatch.Status.COMPLETED
                        || !standing.registrationId().equals(match.loserRegistrationId()))
                    throw new IllegalArgumentException("elimination fact must reference the participant's completed loss");
            }
            if (standing.finalRank() != null && finalStandings.values().stream()
                    .anyMatch(existing -> !existing.registrationId().equals(standing.registrationId())
                            && standing.finalRank().equals(existing.finalRank())))
                throw new IllegalStateException("final rank already belongs to another participant");
            finalStandings.put(standing.registrationId(), standing);
            finalStandingsTouched = true;
        }
        private void validateBracketMatchSlots(TournamentBracketMatch match) {
            int count = (match.participantARegistrationId() == null ? 0 : 1)
                    + (match.participantBRegistrationId() == null ? 0 : 1);
            if ((match.status() == TournamentBracketMatch.Status.BYE && count != 1)
                    || ((match.status() == TournamentBracketMatch.Status.SCHEDULED
                    || match.status() == TournamentBracketMatch.Status.ACTIVE
                    || match.status() == TournamentBracketMatch.Status.COMPLETED) && count != 2))
                throw new IllegalArgumentException("bracket match participant slot count does not match status");
        }
        private void requireTournament(String value) {
            if (!tournamentId.equals(value)) throw new IllegalArgumentException("entity belongs to another tournament");
            if (tournament == null) throw new IllegalArgumentException("tournament does not exist");
        }
        private static String participantKey(int roundNo, String registrationId) { return roundNo + ":" + registrationId; }
    }
}
