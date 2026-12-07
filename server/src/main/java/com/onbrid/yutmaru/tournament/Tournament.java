package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Persisted tournament state. Secret fields contain digests only. */
public record Tournament(
        String id,
        String title,
        int capacity,
        ApprovalMode approvalMode,
        TournamentStatus status,
        boolean manuallyClosed,
        String organizerTokenHash,
        Instant createdAt,
        long version,
        TournamentRules rules) {

    public Tournament {
        Objects.requireNonNull(id);
        Objects.requireNonNull(title);
        Objects.requireNonNull(approvalMode);
        Objects.requireNonNull(status);
        Objects.requireNonNull(organizerTokenHash);
        Objects.requireNonNull(createdAt);
        Objects.requireNonNull(rules);
        if (capacity < 2 || capacity > 128) throw new IllegalArgumentException("capacity");
    }

    public Tournament withState(TournamentStatus next, boolean isManuallyClosed) {
        return new Tournament(id, title, capacity, approvalMode, next, isManuallyClosed,
                organizerTokenHash, createdAt, version + 1, rules);
    }
}
