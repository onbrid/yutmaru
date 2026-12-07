package com.onbrid.yutmaru.tournament;

import java.util.Objects;

/** Final tournament facts; finalRank stays null until ranking policy assigns a place. */
public record TournamentFinalStanding(
        String tournamentId,
        String registrationId,
        Integer finalRank,
        int roundOneWins,
        Integer eliminationRoundNo,
        String eliminationMatchId) {

    public TournamentFinalStanding {
        Objects.requireNonNull(tournamentId, "tournamentId");
        Objects.requireNonNull(registrationId, "registrationId");
        if (tournamentId.isBlank() || registrationId.isBlank())
            throw new IllegalArgumentException("standing identifiers");
        if (finalRank != null && (finalRank < 1 || finalRank > 4))
            throw new IllegalArgumentException("finalRank must be between 1 and 4");
        if (finalRank != null && eliminationRoundNo != null)
            throw new IllegalArgumentException("ranked participant cannot also have elimination facts");
        if (finalRank == null && eliminationRoundNo == null)
            throw new IllegalArgumentException("standing must include a rank or elimination facts");
        if (roundOneWins < 0 || roundOneWins > 65535)
            throw new IllegalArgumentException("roundOneWins");
        if (eliminationRoundNo != null && (eliminationRoundNo < 1 || eliminationRoundNo > 65535))
            throw new IllegalArgumentException("eliminationRoundNo");
        if (eliminationRoundNo != null && eliminationRoundNo > 1 && eliminationMatchId == null)
            throw new IllegalArgumentException("knockout elimination requires a match");
        if (eliminationRoundNo != null && eliminationRoundNo == 1 && eliminationMatchId != null)
            throw new IllegalArgumentException("round-one elimination has no bracket match");
        if (eliminationRoundNo == null && eliminationMatchId != null)
            throw new IllegalArgumentException("eliminationMatchId requires an elimination round");
        if (eliminationMatchId != null && eliminationMatchId.isBlank())
            throw new IllegalArgumentException("eliminationMatchId");
    }
}
