package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Persisted round configuration and lifecycle. Enum names match the V4 schema. */
public record TournamentRound(
        String tournamentId,
        int roundNo,
        Type type,
        Status status,
        int targetQualifiers,
        Instant deadlineAt,
        Instant startedAt,
        Instant endedAt,
        long version) {

    public enum Type { RANDOM_LEAGUE, KNOCKOUT, SEMIFINAL, FINAL, THIRD_PLACE }
    public enum Status { PLANNED, ACTIVE, CLOSING, CLOSED }

    public TournamentRound {
        Objects.requireNonNull(tournamentId, "tournamentId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(status, "status");
        if (tournamentId.isBlank()) throw new IllegalArgumentException("tournamentId");
        if (roundNo < 1) throw new IllegalArgumentException("roundNo");
        if (targetQualifiers < 1) throw new IllegalArgumentException("targetQualifiers");
        if (version < 0) throw new IllegalArgumentException("version");
        if (endedAt != null && startedAt == null) throw new IllegalArgumentException("endedAt requires startedAt");
        if (endedAt != null && endedAt.isBefore(startedAt)) throw new IllegalArgumentException("endedAt before startedAt");
        if (startedAt != null && deadlineAt != null && deadlineAt.isBefore(startedAt))
            throw new IllegalArgumentException("deadlineAt before startedAt");
    }
}
