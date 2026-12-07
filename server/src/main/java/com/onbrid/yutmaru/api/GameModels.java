package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.game.ThrowResult;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public final class GameModels {
    private GameModels() {}
    public record CreateGameRequest(@NotEmpty @Size(min=2,max=4) List<@Valid TeamInput> teams,
            @jakarta.validation.constraints.Min(2) @jakarta.validation.constraints.Max(4) int piecesPerTeam,
            @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(8) Integer playersPerTeam,
            boolean backDoEnabled, BoardEngine.NoPiecesPolicy noPiecesPolicy,
            BoardEngine.StartBackDoPolicy startBackDoPolicy, Boolean determineTeamOrder) {
        public CreateGameRequest(List<TeamInput> teams,int piecesPerTeam,boolean backDoEnabled,
                BoardEngine.NoPiecesPolicy noPiecesPolicy,BoardEngine.StartBackDoPolicy startBackDoPolicy) {
            this(teams,piecesPerTeam,null,backDoEnabled,noPiecesPolicy,startBackDoPolicy,null);
        }
        public CreateGameRequest(List<TeamInput> teams,int piecesPerTeam,boolean backDoEnabled,
                BoardEngine.NoPiecesPolicy noPiecesPolicy,BoardEngine.StartBackDoPolicy startBackDoPolicy,Boolean determineTeamOrder) {
            this(teams,piecesPerTeam,null,backDoEnabled,noPiecesPolicy,startBackDoPolicy,determineTeamOrder);
        }
    }
    public record TeamInput(@NotBlank String name, List<@NotBlank String> participants,
            @JsonSetter(nulls=Nulls.AS_EMPTY) boolean computerControlled) {
        public TeamInput(String name,List<String> participants) { this(name,participants,false); }
    }
    public record JoinGameRequest(@NotBlank @Size(max=12) String name, @NotBlank String teamId) {}
    public record ThrowView(ThrowResult result, String faces) {}
    /** teamIndex is retained as a legacy wire field; both indexes mean the original request order. */
    public record TeamOrderThrow(String teamId,String teamName,int teamIndex,int inputIndex,ThrowResult result,String faces) {}
    public static final class Device {
        public String deviceId; public String label; public String teamId; public Integer participantIndex;
        public boolean isHost; public boolean isCurrentDevice;
        public Device() {}
        public Device(String deviceId,String label,String teamId,Integer participantIndex,boolean isHost) {
            this.deviceId=deviceId; this.label=label; this.teamId=teamId; this.participantIndex=participantIndex; this.isHost=isHost;
        }
    }
    public record DeviceAssignmentRequest(String teamId,Integer participantIndex) {}
    public static final class Piece {
        public String id; public int position = -1; public boolean finished; public List<Integer> trail = new ArrayList<>();
        public Piece() {} public Piece(String id) { this.id=id; }
    }
    public static final class Team {
        public String id; public String name; public int inputIndex; public List<String> participants; public int participantCapacity; public int participantIndex; public int rank;
        public boolean computerControlled;
        public int captureCount; public int capturedPieces; public int stackCount;
        public List<Piece> pieces = new ArrayList<>();
    }
    public static final class GameState {
        public String id; public Instant createdAt=Instant.now(); public String status="PLAYING"; public int activeTeam;
        public String activeParticipant; public boolean backDoEnabled; public int piecesPerTeam;
        public BoardEngine.NoPiecesPolicy noPiecesPolicy; public BoardEngine.StartBackDoPolicy startBackDoPolicy;
        public String extraThrowReason;
        public boolean determineTeamOrderOnStart;
        public boolean canThrow=true; public List<ThrowView> pendingResults=new ArrayList<>(); public ThrowResult selectedResult;
        public boolean determiningTeamOrder; public List<List<Integer>> teamOrderGroups=new ArrayList<>();
        public List<Integer> determinedTeamOrder=new ArrayList<>(); public List<ThrowResult> teamOrderRoundResultsByInputIndex=new ArrayList<>();
        public List<TeamOrderThrow> teamOrderThrows=new ArrayList<>(); public int teamOrderCursor;
        public List<Team> teams=new ArrayList<>(); public int nextRank=1; public long version;
        public List<Device> deviceRoster=new ArrayList<>();
        public int turnNo=1;
        public boolean getLobbyFull() {
            List<Team> humanTeams=teams.stream().filter(team -> !team.computerControlled).toList();
            return !humanTeams.isEmpty() && humanTeams.stream().allMatch(team -> team.participantCapacity>0
                    && team.participants.size() >= team.participantCapacity
                    && team.participants.stream().limit(team.participantCapacity)
                            .allMatch(name -> name != null && !name.isBlank()));
        }
        public boolean isJoinable() { return "LOBBY".equals(status) && !getLobbyFull(); }

        /** Additive wire field describing the command phase of the existing local-play flow. */
        public String getTurnStage() {
            if ("LOBBY".equals(status)) return "LOBBY";
            if ("FINISHED".equals(status)) return "FINISHED";
            if (determiningTeamOrder) return "TEAM_ORDER";
            if (selectedResult != null) return "MOVE";
            if (pendingResults.isEmpty()) return "THROW";
            return canThrow ? "EXTRA_THROW" : "SELECT_RESULT";
        }
    }
    public record RollResponse(GameState game, ThrowView thrown, boolean extraThrowAvailable) {}
    public record SelectResultRequest(@NotBlank String result) {}
    public record MoveRequest(@NotBlank String pieceId, @jakarta.validation.constraints.Min(0) @jakarta.validation.constraints.Max(28) int destination) {}
}
