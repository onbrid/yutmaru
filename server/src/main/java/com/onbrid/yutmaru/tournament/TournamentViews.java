package com.onbrid.yutmaru.tournament;

import java.time.Instant;

/** Explicit response shapes prevent persistence hashes from leaking into JSON/API responses. */
public final class TournamentViews {
    private TournamentViews() {}

    public record PublicTournament(String id, String title, int capacity, int confirmedCount,
                                   int pendingCount, TournamentStatus status, ApprovalMode approvalMode,
                                   boolean manuallyClosed, TournamentRules rules) {
        /** Retains the pre-rules constructor for internal callers. */
        public PublicTournament(String id, String title, int capacity, int confirmedCount,
                                int pendingCount, TournamentStatus status, ApprovalMode approvalMode,
                                boolean manuallyClosed) {
            this(id, title, capacity, confirmedCount, pendingCount, status, approvalMode,
                    manuallyClosed, TournamentRules.defaults());
        }
    }

    public record PublicRegistration(String id, int participantNumber, String displayName, RegistrationStatus status,
                                     Instant appliedAt, String rejectionReason) {}

    /** participantToken echoes the client-held 256-bit Idempotency-Key on initial and replayed responses. */
    public record ApplicationReceipt(String registrationId, int participantNumber, RegistrationStatus status,
                                     String participantToken, boolean replayed) {}

    public record Created(String id, String title, int capacity, TournamentStatus status,
                          ApprovalMode approvalMode, String organizerToken) {}

    public record RoundParticipant(String registrationId, int participantNumber, String displayName,
                                   int wins, TournamentRoundParticipant.Status state,
                                   ParticipantActivityState activityState) {}
    public enum ParticipantActivityState {
        WAITING, CHALLENGE_PENDING, MATCH_ACTIVE, QUALIFIED, ELIMINATED, ACTIVE, ADVANCED, ELIMINATED_BY_MATCH
    }
    public record ChallengeSummary(String challengeId, String otherParticipantRegistrationId,
                                   int otherParticipantNumber, String otherParticipantName,
                                   Instant createdAt, Instant expiresAt, TournamentChallenge.Status status,
                                   String publicGameId) {
        public ChallengeSummary(String challengeId, String otherParticipantRegistrationId,
                                int otherParticipantNumber, String otherParticipantName,
                                Instant createdAt, Instant expiresAt, TournamentChallenge.Status status) {
            this(challengeId, otherParticipantRegistrationId, otherParticipantNumber, otherParticipantName,
                    createdAt, expiresAt, status, null);
        }
    }
    public record WaitingPool(RoundParticipant me, java.util.List<RoundParticipant> opponents,
                              java.util.List<ChallengeSummary> incomingChallenges,
                              java.util.List<ChallengeSummary> outgoingChallenges,
                              java.util.List<ChallengeSummary> activeChallenges) {}
    public record RoundStarted(TournamentRound round, int participantCount) {}
    public record TournamentFinalized(TournamentStatus status, String championRegistrationId, boolean replayed) {}
    public record ChallengeView(String challengeId, String challengerRegistrationId,
                                String challengedRegistrationId, Instant createdAt, Instant expiresAt,
                                Instant respondedAt, TournamentChallenge.Status status, String publicGameId) {
        public ChallengeView(String challengeId, String challengerRegistrationId,
                             String challengedRegistrationId, Instant createdAt, Instant expiresAt,
                             Instant respondedAt, TournamentChallenge.Status status) {
            this(challengeId, challengerRegistrationId, challengedRegistrationId, createdAt, expiresAt,
                    respondedAt, status, null);
        }
    }
    public record Standings(TournamentRound round, java.util.List<RoundParticipant> participants,
                            long activeChallengeCount) {}

    public record BracketRoundCreated(TournamentRound round,
                                      java.util.List<TournamentRoundParticipant> participants,
                                      java.util.List<TournamentBracketMatch> matches,
                                      boolean replayed) {
        public BracketRoundCreated {
            participants = java.util.List.copyOf(participants);
            matches = java.util.List.copyOf(matches);
        }
    }

    /** Saved bracket snapshot shared by participant and manager recovery screens. */
    public record BracketSnapshot(java.util.List<BracketRoundSnapshot> rounds,
                                  java.util.List<FinalStandingSnapshot> finalStandings) {
        public BracketSnapshot {
            rounds = java.util.List.copyOf(rounds);
            finalStandings = java.util.List.copyOf(finalStandings);
        }
        public BracketSnapshot(java.util.List<BracketRoundSnapshot> rounds) { this(rounds, java.util.List.of()); }
    }
    public record FinalStandingSnapshot(String registrationId, int participantNumber, String displayName,
                                        Integer finalRank, int roundOneWins, Integer eliminationRoundNo,
                                        String eliminationMatchId) { }
    public record BracketRoundSnapshot(int roundNo, TournamentRound.Type type, TournamentRound.Status status,
                                       int targetQualifiers, Instant deadlineAt, Instant startedAt, Instant endedAt,
                                       long version, java.util.List<BracketParticipantSnapshot> participants,
                                       java.util.List<BracketMatchSnapshot> matches) {
        public BracketRoundSnapshot {
            participants = java.util.List.copyOf(participants);
            matches = java.util.List.copyOf(matches);
        }
    }
    public record BracketParticipantSnapshot(String registrationId, int participantNumber, String displayName,
                                             TournamentRoundParticipant.Status state) { }
    public record BracketMatchSnapshot(String matchId, int matchOrder, String participantARegistrationId,
                                       String participantBRegistrationId, TournamentBracketMatch.Status status,
                                       String winnerRegistrationId, String loserRegistrationId,
                                       String publicGameId) { }

    /** Public projection for starting or recovering one bracket match game. */
    public record BracketGameStarted(String matchId, String publicGameId,
                                     TournamentBracketMatch.Status status, boolean replayed) {}

    /** Public result projection. Never includes the database-internal numeric game ID. */
    public record ChallengeResult(String challengeId, String publicGameId, String tournamentId, int roundNo,
                                  String winnerRegistrationId, String loserRegistrationId,
                                  long gameVersion, Instant gameEndedAt, Instant consumedAt) {
        public static ChallengeResult from(TournamentMatchGame result) {
            return new ChallengeResult(result.challengeId(), result.publicGameId(), result.tournamentId(),
                    result.roundNo(), result.winnerRegistrationId(), result.loserRegistrationId(),
                    result.gameVersion(), result.gameEndedAt(), result.consumedAt());
        }
    }
}
