package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Immutable configuration and progress snapshot for the tournament's first round. */
public final class RoundOneProgress {
    public static final int WINS_TO_QUALIFY = 3;

    public enum Status {
        READY,
        ACTIVE,
        CLOSING,
        CLOSED
    }

    public enum ParticipantStatus {
        WAITING,
        QUALIFIED
    }

    public record Standing(int wins, ParticipantStatus status) {
        public Standing {
            if (wins < 0) throw new IllegalArgumentException("wins cannot be negative");
            Objects.requireNonNull(status, "status");
        }
    }

    private record Match(String firstParticipantId, String secondParticipantId) {}
    private record Result(String winnerId, String loserId) {}

    private final int advancementTarget;
    private final Set<String> confirmedParticipantIds;
    private final Instant deadline;
    private final Status status;
    private final Map<String, Integer> winsByParticipant;
    private final Map<String, Match> activeMatches;
    private final Map<String, Result> completedMatches;

    public RoundOneProgress(int advancementTarget, Set<String> confirmedParticipantIds, Instant deadline) {
        this(advancementTarget, validateParticipants(confirmedParticipantIds), deadline,
                Status.READY, Map.of(), Map.of(), Map.of());
    }

    private RoundOneProgress(int advancementTarget, Set<String> confirmedParticipantIds, Instant deadline,
                             Status status, Map<String, Integer> winsByParticipant,
                             Map<String, Match> activeMatches, Map<String, Result> completedMatches) {
        if (confirmedParticipantIds.isEmpty())
            throw new IllegalArgumentException("confirmedParticipantIds must not be empty");
        if (advancementTarget < 1 || advancementTarget > confirmedParticipantIds.size())
            throw new IllegalArgumentException("advancementTarget must be between 1 and confirmed participants");
        this.advancementTarget = advancementTarget;
        this.confirmedParticipantIds = Set.copyOf(confirmedParticipantIds);
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        this.status = Objects.requireNonNull(status, "status");
        this.winsByParticipant = Map.copyOf(winsByParticipant);
        this.activeMatches = Map.copyOf(activeMatches);
        this.completedMatches = Map.copyOf(completedMatches);
    }

    public int advancementTarget() {
        return advancementTarget;
    }

    public int confirmedParticipantCount() {
        return confirmedParticipantIds.size();
    }

    public Instant deadline() {
        return deadline;
    }

    public Status status() {
        return status;
    }

    public RoundOneProgress start() {
        requireStatus(Status.READY, "only a ready round can start");
        return copy(Status.ACTIVE, winsByParticipant, activeMatches, completedMatches);
    }

    /** Registers a match accepted before closing; it can finish while the round is CLOSING. */
    public RoundOneProgress approveMatch(String matchId, String firstParticipantId, String secondParticipantId) {
        if (status != Status.ACTIVE || !acceptsNewChallenges())
            throw new IllegalStateException("round does not accept new matches");
        String id = requireValue(matchId, "matchId");
        String first = requireParticipant(firstParticipantId);
        String second = requireParticipant(secondParticipantId);
        if (first.equals(second)) throw new IllegalArgumentException("participants must differ");
        if (activeMatches.containsKey(id) || completedMatches.containsKey(id))
            throw new IllegalArgumentException("matchId has already been used");
        if (isQualified(first) || isQualified(second))
            throw new IllegalStateException("qualified participants cannot start another match");
        for (Match active : activeMatches.values()) {
            if (active.firstParticipantId().equals(first) || active.secondParticipantId().equals(first)
                    || active.firstParticipantId().equals(second) || active.secondParticipantId().equals(second))
                throw new IllegalStateException("participant already has an active match");
        }
        Map<String, Match> nextMatches = new HashMap<>(activeMatches);
        nextMatches.put(id, new Match(first, second));
        return copy(status, winsByParticipant, nextMatches, completedMatches);
    }

    /**
     * Applies an approved match result. Exact retries are idempotent. Results remain admissible
     * while CLOSING so approved games drain; finishClosing refuses to close with games active.
     */
    public RoundOneProgress recordResult(String matchId, String winnerId, String loserId) {
        String id = requireValue(matchId, "matchId");
        String winner = requireParticipant(winnerId);
        String loser = requireParticipant(loserId);
        if (winner.equals(loser)) throw new IllegalArgumentException("winner and loser must differ");

        Result result = new Result(winner, loser);
        Result prior = completedMatches.get(id);
        if (prior != null) {
            if (!prior.equals(result)) throw new IllegalArgumentException("conflicting result for completed match");
            return this;
        }
        if (status != Status.ACTIVE && status != Status.CLOSING)
            throw new IllegalStateException("results can only be recorded while active or closing");
        Match match = activeMatches.get(id);
        if (match == null) throw new IllegalArgumentException("match is not active");
        if (!(match.firstParticipantId().equals(winner) && match.secondParticipantId().equals(loser))
                && !(match.firstParticipantId().equals(loser) && match.secondParticipantId().equals(winner)))
            throw new IllegalArgumentException("result participants do not match the approved game");

        Map<String, Integer> nextWins = new HashMap<>(winsByParticipant);
        nextWins.merge(winner, 1, Integer::sum);
        Map<String, Match> nextActiveMatches = new HashMap<>(activeMatches);
        nextActiveMatches.remove(id);
        Map<String, Result> nextCompletedMatches = new HashMap<>(completedMatches);
        nextCompletedMatches.put(id, result);

        Status nextStatus = status == Status.CLOSING || countQualified(nextWins) >= advancementTarget
                ? Status.CLOSING : Status.ACTIVE;
        return copy(nextStatus, nextWins, nextActiveMatches, nextCompletedMatches);
    }

    public RoundOneProgress forceClose(Instant now) {
        Objects.requireNonNull(now, "now");
        requireStatus(Status.ACTIVE, "only an active round can be force-closed");
        if (now.isBefore(deadline)) throw new IllegalStateException("round deadline has not elapsed");
        return copy(Status.CLOSING, winsByParticipant, activeMatches, completedMatches);
    }

    /** Completes closing only after every already-approved match has produced a result. */
    public RoundOneProgress finishClosing() {
        requireStatus(Status.CLOSING, "only a closing round can be completed");
        if (!activeMatches.isEmpty()) throw new IllegalStateException("approved matches are still active");
        return copy(Status.CLOSED, winsByParticipant, activeMatches, completedMatches);
    }

    public boolean acceptsNewChallenges() {
        return status == Status.ACTIVE && qualifiedCount() < advancementTarget;
    }

    public boolean isParticipant(String participantId) {
        return confirmedParticipantIds.contains(requireValue(participantId, "participantId"));
    }

    public int winsFor(String participantId) {
        return winsByParticipant.getOrDefault(requireParticipant(participantId), 0);
    }

    public Standing standingFor(String participantId) {
        int wins = winsFor(participantId);
        return new Standing(wins, wins >= WINS_TO_QUALIFY
                ? ParticipantStatus.QUALIFIED : ParticipantStatus.WAITING);
    }

    public int qualifiedCount() {
        return Math.toIntExact(countQualified(winsByParticipant));
    }

    public int activeMatchCount() {
        return activeMatches.size();
    }

    public Map<String, Integer> winsByParticipant() {
        return winsByParticipant;
    }

    private boolean isQualified(String participantId) {
        return winsFor(participantId) >= WINS_TO_QUALIFY;
    }

    private String requireParticipant(String participantId) {
        String id = requireValue(participantId, "participantId");
        if (!confirmedParticipantIds.contains(id))
            throw new IllegalArgumentException("participant is not confirmed for this tournament");
        return id;
    }

    private static Set<String> validateParticipants(Set<String> participantIds) {
        Objects.requireNonNull(participantIds, "confirmedParticipantIds");
        Set<String> copy = new HashSet<>();
        for (String id : participantIds) copy.add(requireValue(id, "participantId"));
        return Set.copyOf(copy);
    }

    private static String requireValue(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) throw new IllegalArgumentException(name + " cannot be blank");
        return value;
    }

    private static long countQualified(Map<String, Integer> wins) {
        return wins.values().stream().filter(value -> value >= WINS_TO_QUALIFY).count();
    }

    private RoundOneProgress copy(Status nextStatus, Map<String, Integer> nextWins,
                                  Map<String, Match> nextActiveMatches, Map<String, Result> nextCompletedMatches) {
        return new RoundOneProgress(advancementTarget, confirmedParticipantIds, deadline,
                nextStatus, nextWins, nextActiveMatches, nextCompletedMatches);
    }

    private void requireStatus(Status expected, String message) {
        if (status != expected) throw new IllegalStateException(message);
    }
}
