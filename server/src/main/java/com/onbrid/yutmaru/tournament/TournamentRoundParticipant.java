package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** A registration's standing in one persisted tournament round. */
public record TournamentRoundParticipant(
        String tournamentId,
        int roundNo,
        String registrationId,
        int wins,
        Status status,
        Instant createdAt,
        long version) {

    public enum Status { WAITING, QUALIFIED, ELIMINATED, ACTIVE, ADVANCED, ELIMINATED_BY_MATCH }

    public TournamentRoundParticipant {
        Objects.requireNonNull(tournamentId, "tournamentId");
        Objects.requireNonNull(registrationId, "registrationId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        if (tournamentId.isBlank() || registrationId.isBlank()) throw new IllegalArgumentException("participant identifiers");
        if (roundNo < 1 || wins < 0 || version < 0) throw new IllegalArgumentException("round participant values");
        if (status == Status.QUALIFIED && wins < 3) throw new IllegalArgumentException("qualified participant requires at least 3 wins");
    }
}
