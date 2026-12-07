package com.onbrid.yutmaru.tournament;

import java.time.Instant;
import java.util.Objects;

/** Immutable, server-derived record of a scored tournament game. */
public record TournamentMatchGame(String challengeId, String publicGameId, long gameId,
        String tournamentId, int roundNo, String winnerRegistrationId, String loserRegistrationId,
        long gameVersion, Instant gameEndedAt, Instant consumedAt) {
    public TournamentMatchGame {
        Objects.requireNonNull(challengeId);
        Objects.requireNonNull(publicGameId);
        Objects.requireNonNull(tournamentId);
        Objects.requireNonNull(winnerRegistrationId);
        Objects.requireNonNull(loserRegistrationId);
        Objects.requireNonNull(gameEndedAt);
        Objects.requireNonNull(consumedAt);
        if (gameId <= 0 || roundNo != 1 || gameVersion < 0 || winnerRegistrationId.equals(loserRegistrationId))
            throw new IllegalArgumentException("invalid tournament match result");
    }
}
