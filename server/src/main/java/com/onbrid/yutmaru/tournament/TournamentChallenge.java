package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Immutable first-round challenge and its lifecycle state. */
public record TournamentChallenge(
        String challengeId,
        String tournamentId,
        String challengerParticipantId,
        String challengedParticipantId,
        Instant createdAt,
        Instant expiresAt,
        Instant respondedAt,
        Long gameId,
        Status status) {

    public enum Status {
        PENDING,
        ACCEPTED,
        ACTIVE,
        COMPLETED,
        DECLINED,
        CANCELLED,
        EXPIRED,
        CANCELLED_BY_ROUND_CLOSE
    }

    public TournamentChallenge {
        challengeId = requireId(challengeId, "challengeId");
        tournamentId = requireId(tournamentId, "tournamentId");
        challengerParticipantId = requireId(challengerParticipantId, "challengerParticipantId");
        challengedParticipantId = requireId(challengedParticipantId, "challengedParticipantId");
        if (challengerParticipantId.equals(challengedParticipantId)) {
            throw new IllegalArgumentException("challenge participants must differ");
        }
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        Objects.requireNonNull(status, "status");
        if (gameId != null && gameId <= 0) throw new IllegalArgumentException("gameId must be positive");
        boolean responseRequired = status == Status.ACCEPTED || status == Status.ACTIVE
                || status == Status.COMPLETED || status == Status.DECLINED;
        if (responseRequired != (respondedAt != null))
            throw new IllegalArgumentException("respondedAt does not match challenge status");
        boolean gameRequired = status == Status.ACTIVE || status == Status.COMPLETED;
        if (gameRequired != (gameId != null))
            throw new IllegalArgumentException("gameId does not match challenge status");
        if (respondedAt != null && respondedAt.isBefore(createdAt))
            throw new IllegalArgumentException("respondedAt cannot precede createdAt");
    }

    /** The challenged participant may accept only before the expiry instant. */
    public TournamentChallenge accept(String actorParticipantId, Instant now) {
        requireActor(actorParticipantId, challengedParticipantId, "only the challenged participant may accept");
        Objects.requireNonNull(now, "now");
        if (status == Status.ACCEPTED) return this;
        requirePending();
        if (!now.isBefore(expiresAt)) {
            throw new IllegalStateException("challenge has expired");
        }
        return with(Status.ACCEPTED, now, null);
    }

    /** The challenged participant may decline the request. */
    public TournamentChallenge decline(String actorParticipantId, Instant now) {
        requireActor(actorParticipantId, challengedParticipantId, "only the challenged participant may decline");
        Objects.requireNonNull(now, "now");
        if (status == Status.DECLINED || status == Status.EXPIRED) return this;
        requirePending();
        if (!now.isBefore(expiresAt)) return with(Status.EXPIRED, null, null);
        return with(Status.DECLINED, now, null);
    }

    /** The challenger may withdraw the request. */
    public TournamentChallenge cancel(String actorParticipantId, Instant now) {
        requireActor(actorParticipantId, challengerParticipantId, "only the challenger may cancel");
        Objects.requireNonNull(now, "now");
        if (status == Status.CANCELLED || status == Status.EXPIRED) return this;
        requirePending();
        if (!now.isBefore(expiresAt)) return with(Status.EXPIRED, null, null);
        return with(Status.CANCELLED, null, null);
    }

    /** Expiry is inclusive: the request expires at now == expiresAt. */
    public TournamentChallenge expire(Instant now) {
        Objects.requireNonNull(now, "now");
        if (status == Status.EXPIRED) return this;
        requirePending();
        if (now.isBefore(expiresAt)) {
            throw new IllegalStateException("challenge has not expired");
        }
        return with(Status.EXPIRED, null, null);
    }

    /** Called by the organizer/round-closing flow to invalidate an unaccepted request. */
    public TournamentChallenge cancelByRoundClose(Instant now) {
        Objects.requireNonNull(now, "now");
        if (status == Status.CANCELLED_BY_ROUND_CLOSE || status == Status.EXPIRED) return this;
        requirePending();
        if (!now.isBefore(expiresAt)) return with(Status.EXPIRED, null, null);
        return with(Status.CANCELLED_BY_ROUND_CLOSE, null, null);
    }

    /** Attach the real server-created game when recovering an accepted challenge. */
    public TournamentChallenge activate(long actualGameId) {
        if (actualGameId <= 0) throw new IllegalArgumentException("gameId must be positive");
        if (status == Status.ACTIVE && gameId == actualGameId) return this;
        if (status != Status.ACCEPTED) throw new IllegalStateException("only an accepted challenge can become active");
        return with(Status.ACTIVE, respondedAt, actualGameId);
    }

    /** Complete the active challenge without changing its persisted game association. */
    public TournamentChallenge complete() {
        if (status == Status.COMPLETED) return this;
        if (status != Status.ACTIVE) throw new IllegalStateException("only an active challenge can complete");
        return with(Status.COMPLETED, respondedAt, gameId);
    }

    private void requirePending() {
        if (status != Status.PENDING) {
            throw new IllegalStateException("only a pending challenge can transition");
        }
    }

    private TournamentChallenge with(Status nextStatus, Instant nextRespondedAt, Long nextGameId) {
        return new TournamentChallenge(challengeId, tournamentId, challengerParticipantId,
                challengedParticipantId, createdAt, expiresAt, nextRespondedAt, nextGameId, nextStatus);
    }

    private static void requireActor(String actorId, String expectedId, String message) {
        String actor = requireId(actorId, "actorParticipantId");
        if (!actor.equals(expectedId)) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String requireId(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
