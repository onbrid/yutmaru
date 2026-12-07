package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Immutable persisted bracket pairing. Round one remains represented by challenges. */
public record TournamentBracketMatch(
        String id,
        String tournamentId,
        int roundNo,
        int matchOrder,
        String participantARegistrationId,
        String participantBRegistrationId,
        Status status,
        String winnerRegistrationId,
        String loserRegistrationId,
        String publicGameId,
        Long gameId,
        Long resultGameVersion,
        Instant resultGameEndedAt,
        Instant resultConsumedAt,
        Instant createdAt,
        long version) {

    public enum Status { SCHEDULED, ACTIVE, COMPLETED, BYE, CANCELLED }

    public TournamentBracketMatch {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(tournamentId, "tournamentId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        if (id.isBlank() || tournamentId.isBlank()) throw new IllegalArgumentException("match identifiers");
        if (roundNo < 2 || matchOrder < 1 || version < 0) throw new IllegalArgumentException("match values");
        if (participantARegistrationId == null && participantBRegistrationId == null)
            throw new IllegalArgumentException("match requires a participant");
        if (participantARegistrationId != null && participantARegistrationId.equals(participantBRegistrationId))
            throw new IllegalArgumentException("a participant cannot occupy both slots");
        if (status == Status.SCHEDULED && (participantARegistrationId == null || participantBRegistrationId == null))
            throw new IllegalArgumentException("scheduled match requires two participants");
        if (status == Status.ACTIVE && (participantARegistrationId == null || participantBRegistrationId == null
                || publicGameId == null || gameId == null))
            throw new IllegalArgumentException("active match requires two participants and a server game identity");
        if (status == Status.BYE) {
            if ((participantARegistrationId == null) == (participantBRegistrationId == null))
                throw new IllegalArgumentException("bye requires exactly one participant slot");
            String soleParticipant = participantARegistrationId != null
                    ? participantARegistrationId : participantBRegistrationId;
            if (winnerRegistrationId == null || !soleParticipant.equals(winnerRegistrationId)
                    || loserRegistrationId != null || gameId != null || publicGameId != null
                    || resultGameVersion != null || resultGameEndedAt != null || resultConsumedAt != null)
                throw new IllegalArgumentException("bye must advance its sole participant without a game");
        }
        if (status == Status.COMPLETED) {
            if (participantARegistrationId == null || participantBRegistrationId == null
                    || winnerRegistrationId == null || loserRegistrationId == null
                    || winnerRegistrationId.equals(loserRegistrationId)
                    || !(winnerRegistrationId.equals(participantARegistrationId)
                    || winnerRegistrationId.equals(participantBRegistrationId))
                    || !(loserRegistrationId.equals(participantARegistrationId)
                    || loserRegistrationId.equals(participantBRegistrationId))
                    || publicGameId == null || gameId == null || resultGameVersion == null
                    || resultGameEndedAt == null || resultConsumedAt == null)
                throw new IllegalArgumentException("completed match requires game identity and authoritative result snapshot");
        } else if (status != Status.BYE && (winnerRegistrationId != null || loserRegistrationId != null
                || resultGameVersion != null || resultGameEndedAt != null || resultConsumedAt != null)) {
            throw new IllegalArgumentException("only completed matches may contain a result snapshot");
        }
        boolean hasAnyGameIdentity = publicGameId != null || gameId != null;
        if ((publicGameId == null) != (gameId == null)) throw new IllegalArgumentException("game identity must be paired");
        if (hasAnyGameIdentity && status != Status.ACTIVE && status != Status.COMPLETED)
            throw new IllegalArgumentException("only active or completed matches may reference a game");
        if (gameId != null && gameId <= 0) throw new IllegalArgumentException("gameId");
        if ((resultGameVersion == null) != (resultGameEndedAt == null)
                || (resultGameVersion == null) != (resultConsumedAt == null))
            throw new IllegalArgumentException("result snapshot fields must be complete");
        if (resultGameVersion != null && (status != Status.COMPLETED || resultGameVersion < 0 || gameId == null))
            throw new IllegalArgumentException("result snapshot requires a completed game");
        if (status == Status.ACTIVE && (winnerRegistrationId != null || loserRegistrationId != null
                || resultGameVersion != null || resultGameEndedAt != null || resultConsumedAt != null))
            throw new IllegalArgumentException("active match cannot contain a result snapshot");
    }

    public boolean containsParticipant(String registrationId) {
        return Objects.equals(participantARegistrationId, registrationId)
                || Objects.equals(participantBRegistrationId, registrationId);
    }
}
