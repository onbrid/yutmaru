package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Persisted application. Raw participant tokens and device identifiers are never stored. */
public record TournamentRegistration(
        String id,
        String tournamentId,
        int participantNumber,
        String displayName,
        String participantTokenHash,
        RegistrationStatus status,
        Instant appliedAt,
        String rejectionReason,
        String supersededByRegistrationId) {

    public TournamentRegistration {
        Objects.requireNonNull(id);
        Objects.requireNonNull(tournamentId);
        Objects.requireNonNull(displayName);
        Objects.requireNonNull(participantTokenHash);
        Objects.requireNonNull(status);
        Objects.requireNonNull(appliedAt);
        if (participantNumber < 1) throw new IllegalArgumentException("participantNumber");
    }

    public TournamentRegistration withStatus(RegistrationStatus next, String reason) {
        return new TournamentRegistration(id, tournamentId, participantNumber, displayName,
                participantTokenHash, next, appliedAt, reason, supersededByRegistrationId);
    }

    public TournamentRegistration supersededBy(String replacementId) {
        return new TournamentRegistration(id, tournamentId, participantNumber, displayName,
                participantTokenHash, RegistrationStatus.SUPERSEDED, appliedAt, rejectionReason, replacementId);
    }
}
