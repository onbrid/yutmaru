package com.onbrid.yutmaru.tournament;

import com.onbrid.yutmaru.api.GameModels.GameState;
import com.onbrid.yutmaru.api.GameModels.Piece;
import com.onbrid.yutmaru.api.GameModels.Team;
import java.util.ArrayList;
import java.util.List;
import java.time.Instant;
import java.util.UUID;

/** Builds the same initial playable state as a standard two-team game, from snapshotted tournament rules. */
final class TournamentGameFactory {
    private TournamentGameFactory() {}

    static GameState create(TournamentRules rules, String firstPlayer, String secondPlayer) {
        return create(rules, firstPlayer, secondPlayer, Instant.now());
    }

    static GameState create(TournamentRules rules, String firstPlayer, String secondPlayer, Instant createdAt) {
        if (createdAt == null) throw new IllegalArgumentException("createdAt is required");
        GameState game = new GameState();
        game.createdAt = createdAt;
        game.id = UUID.randomUUID().toString();
        game.status = "PLAYING";
        game.piecesPerTeam = rules.piecesPerTeam();
        game.backDoEnabled = rules.backDoEnabled();
        game.noPiecesPolicy = rules.noPiecesPolicy();
        game.startBackDoPolicy = rules.startBackDoPolicy();
        game.determineTeamOrderOnStart = rules.determineTeamOrder();
        game.activeTeam = 0;
        game.activeParticipant = firstPlayer;
        for (int teamIndex = 0; teamIndex < 2; teamIndex++) {
            Team team = new Team();
            team.id = "T" + (teamIndex + 1);
            team.inputIndex = teamIndex;
            team.name = teamIndex == 0 ? "참가자 1" : "참가자 2";
            team.participantCapacity = 1;
            team.participants = new ArrayList<>(List.of(teamIndex == 0 ? firstPlayer : secondPlayer));
            for (int pieceIndex = 1; pieceIndex <= game.piecesPerTeam; pieceIndex++)
                team.pieces.add(new Piece(team.id + "-P" + pieceIndex));
            game.teams.add(team);
        }
        if (rules.determineTeamOrder()) {
            game.determiningTeamOrder = true;
            game.turnNo = 0;
            game.canThrow = false;
            game.teamOrderGroups.add(new ArrayList<>(List.of(0, 1)));
            game.teamOrderRoundResultsByInputIndex.add(null);
            game.teamOrderRoundResultsByInputIndex.add(null);
        }
        return game;
    }
}
