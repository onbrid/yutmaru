package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Append-only audit record written in the same aggregate transaction as its state change. */
public record TournamentEvent(String id, String tournamentId, Instant occurredAt,
                              String action, String actorType, String actorId,
                              String entityType, String entityId,
                              String stateBefore, String stateAfter, String reason) {
    public TournamentEvent {
        Objects.requireNonNull(id);
        Objects.requireNonNull(tournamentId);
        Objects.requireNonNull(occurredAt);
        Objects.requireNonNull(action);
        Objects.requireNonNull(actorType);
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(entityType);
        Objects.requireNonNull(entityId);
        Objects.requireNonNull(stateAfter);
    }
}
