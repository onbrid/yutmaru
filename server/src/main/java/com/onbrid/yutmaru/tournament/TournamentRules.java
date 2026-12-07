package com.onbrid.yutmaru.tournament;

import com.onbrid.yutmaru.game.BoardEngine;

/** Immutable snapshot of the game rules selected when a tournament is created. */
public record TournamentRules(
        int piecesPerTeam,
        boolean backDoEnabled,
        BoardEngine.NoPiecesPolicy noPiecesPolicy,
        BoardEngine.StartBackDoPolicy startBackDoPolicy,
        boolean determineTeamOrder) {

    public TournamentRules {
        if (piecesPerTeam < 2 || piecesPerTeam > 4)
            throw new IllegalArgumentException("piecesPerTeam must be between 2 and 4");
        if (noPiecesPolicy == null) throw new IllegalArgumentException("noPiecesPolicy is required");
        if (startBackDoPolicy == null) throw new IllegalArgumentException("startBackDoPolicy is required");
    }

    /** Mirrors the current game setup defaults in the frontend. */
    public static TournamentRules defaults() {
        return new TournamentRules(4, false, BoardEngine.NoPiecesPolicy.PLACE_FIRST,
                BoardEngine.StartBackDoPolicy.LAST_BEFORE_START, true);
    }
}
