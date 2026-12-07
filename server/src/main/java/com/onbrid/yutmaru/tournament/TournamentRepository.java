package com.onbrid.yutmaru.tournament;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Atomic aggregate boundary. Implementations must commit a transaction only on success. */
public interface TournamentRepository {
    <T> T transact(String tournamentId, Function<Transaction, T> work);

    interface Transaction {
        Optional<Tournament> tournament();
        void saveTournament(Tournament tournament);
        List<TournamentRegistration> registrations();
        Optional<TournamentRegistration> registrationById(String registrationId);
        Optional<TournamentIdempotency> idempotencyByKeyHash(String keyHash);
        void saveIdempotency(TournamentIdempotency entry);
        void saveRegistration(TournamentRegistration registration);
        List<TournamentEvent> tournamentEvents();
        void appendEvent(TournamentEvent event);
        Optional<TournamentRound> round(int roundNo);
        List<TournamentRound> rounds();
        void saveRound(TournamentRound round);
        List<TournamentRoundParticipant> roundParticipants(int roundNo);
        Optional<TournamentRoundParticipant> roundParticipant(int roundNo, String registrationId);
        void saveRoundParticipant(TournamentRoundParticipant participant);
        Optional<TournamentChallenge> challenge(String challengeId);
        List<TournamentChallenge> challenges(int roundNo);
        void saveChallenge(TournamentChallenge challenge);
        Optional<TournamentMatchGame> matchGameByChallengeId(String challengeId);
        Optional<TournamentMatchGame> matchGameByGameId(long gameId);
        void saveMatchGame(TournamentMatchGame result);
        Optional<TournamentBracketMatch> bracketMatch(int roundNo, String matchId);
        List<TournamentBracketMatch> bracketMatches(int roundNo);
        void saveBracketMatch(TournamentBracketMatch match);
        List<TournamentFinalStanding> finalStandings();
        Optional<TournamentFinalStanding> finalStanding(String registrationId);
        void saveFinalStanding(TournamentFinalStanding standing);
    }
}
