package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.api.GameModels.*;
import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.game.ThrowClassifier;
import com.onbrid.yutmaru.game.ThrowResult;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.BooleanSupplier;
import com.onbrid.yutmaru.storage.GameRepository;
import com.onbrid.yutmaru.storage.InMemoryGameRepository;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Supplier;

@Service
public class GameService {
    private static final int COMPUTER_PROGRESS_VALUE = 1_000;
    private static final int COMPUTER_CAPTURE_BASE_VALUE = 7_000;
    private static final int COMPUTER_CAPTURE_PROGRESS_VALUE = 350;
    private static final int COMPUTER_CAPTURE_CONTINUATION_VALUE = 32_000;
    private static final int COMPUTER_CAPTURE_REENTRY_COST = 1_500;
    private static final int COMPUTER_CAPTURE_PROGRESS_LOSS_PER_STEP = COMPUTER_PROGRESS_VALUE;
    private static final int COMPUTER_MISSED_CAPTURE_PENALTY_PERMILLE = 1_750;
    private static final int COMPUTER_CHASE_BONUS_PER_THROW = 650;
    private static final int COMPUTER_RESULT_SEARCH_BEAM_WIDTH = 48;
    private static final int COMPUTER_EXACT_PENDING_RESULT_LIMIT = 8;
    private final Map<Integer,Integer> computerDistanceCache=new HashMap<>();
    private final Map<Long,Integer> computerRouteDistanceCache=new HashMap<>();
    private final Map<String,ComputerPlan> computerPlans=new HashMap<>();
    private final GameRepository games;
    private final BooleanSupplier nextStickIsBack;
    private final ObjectMapper json;
    @Autowired
    public GameService(GameRepository games, ObjectMapper json) { this(games,new Random()::nextBoolean,json); }
    public GameService(GameRepository games) { this(games,new Random()::nextBoolean); }
    public GameService(GameRepository games,BooleanSupplier nextStickIsBack) {
        this(games,nextStickIsBack,new ObjectMapper());
    }
    public GameService(GameRepository games,BooleanSupplier nextStickIsBack,ObjectMapper json) {
        this.games=games; this.nextStickIsBack=Objects.requireNonNull(nextStickIsBack); this.json=Objects.requireNonNull(json);
    }

    /** Retains source compatibility for existing direct service tests. */
    public GameService() { this(new InMemoryGameRepository()); }

    public GameState create(CreateGameRequest request) {
        throw new IllegalStateException("creator device id is required");
    }
    public GameState create(CreateGameRequest request,String deviceId) {
        validateDeviceId(deviceId);
        boolean lobby = request.playersPerTeam()!=null;
        if(lobby && (request.playersPerTeam()<1 || request.playersPerTeam()>8))
            throw new IllegalArgumentException("playersPerTeam must be between 1 and 8");
        if(lobby && request.teams().stream().anyMatch(team->team.computerControlled()
                || team.participants()!=null && !team.participants().isEmpty()))
            throw new IllegalArgumentException("QR lobby creation requires human teams with empty participant lists");
        GameState g=new GameState(); g.id=UUID.randomUUID().toString(); g.piecesPerTeam=request.piecesPerTeam();
        g.status=lobby?"LOBBY":"PLAYING";
        g.determineTeamOrderOnStart=Boolean.TRUE.equals(request.determineTeamOrder());
        g.backDoEnabled=request.backDoEnabled(); g.noPiecesPolicy=Objects.requireNonNullElse(request.noPiecesPolicy(), BoardEngine.NoPiecesPolicy.SPEND_ONLY);
        g.startBackDoPolicy=Objects.requireNonNullElse(request.startBackDoPolicy(), BoardEngine.StartBackDoPolicy.LAST_BEFORE_START);
        for(int t=0;t<request.teams().size();t++) { TeamInput in=request.teams().get(t); Team team=new Team(); team.id="T"+(t+1); team.inputIndex=t; team.name=in.name(); team.computerControlled=in.computerControlled();
            int capacity=lobby?request.playersPerTeam():in.participants()==null?0:in.participants().size();
            team.participantCapacity=capacity;
            team.participants=new ArrayList<>(lobby?Collections.nCopies(capacity,""):Objects.requireNonNullElse(in.participants(),List.of()));
            for(int i=1;i<=g.piecesPerTeam;i++) team.pieces.add(new Piece("T"+(t+1)+"-P"+i)); g.teams.add(team); }
        if(g.teams.get(0).computerControlled) throw new IllegalArgumentException("first team cannot be computer-controlled when creating a game");
        if(lobby) {
            g.deviceRoster.add(new Device(deviceId,"접속 기기 1",null,null,true));
        } else {
            for(Team team:g.teams) if(!team.computerControlled && (team.participants.isEmpty()
                    || team.participants.stream().anyMatch(name->name==null || name.isBlank())))
                throw new IllegalArgumentException("human teams require participant names");
            g.activeParticipant=g.teams.get(0).participants.get(0);
            g.deviceRoster.add(new Device(deviceId,"접속 기기 1",g.teams.get(0).id,0,true));
            if(g.determineTeamOrderOnStart) startTeamOrder(g);
        }
        games.save(g);
        return stateForDevice(g,deviceId);
    }
    public synchronized GameState get(String id) {
        throw new IllegalStateException("requesting device id is required");
    }
    public synchronized GameState get(String id,String deviceId) {
        validateDeviceId(deviceId);
        GameState game=games.findById(id);
        ensureRoster(game);
        if(findDevice(game,deviceId)==null && "LOBBY".equals(game.status)) {
            game.deviceRoster.add(new Device(deviceId,"접속 기기 "+(game.deviceRoster.size()+1),null,null,false));
            games.save(game);
        }
        if("PLAYING".equals(game.status) && !game.teams.isEmpty()
                && game.teams.get(game.activeTeam).computerControlled) {
            advanceComputerOneCommand(game);
        }
        return stateForDevice(games.findById(id),deviceId);
    }
    public synchronized GameState join(String id,String deviceId,JoinGameRequest request) {
        validateDeviceId(deviceId);
        if(games.findTournamentGameIdentityByPublicId(id)!=null
                || games.findTournamentBracketGameIdentityByPublicId(id)!=null)
            throw new LobbyJoinConflictException("Tournament games require participant capability admission");
        GameState game=games.findById(id); ensureRoster(game);
        String name=request.name()==null?"":request.name().trim();
        if(name.isBlank() || name.length()>12) throw new IllegalArgumentException("participant name must be 1 to 12 characters");
        Device device=findDevice(game,deviceId);
        if(device!=null && device.teamId!=null) {
            String assignedTeamId=device.teamId;
            Team existing=game.teams.stream().filter(team->team.id.equals(assignedTeamId)).findFirst().orElse(null);
            if(existing!=null && device.participantIndex!=null && device.participantIndex>=0
                    && device.participantIndex<existing.participants.size()
                    && Objects.equals(existing.participants.get(device.participantIndex),name))
                return stateForDevice(game,deviceId);
            throw new LobbyJoinConflictException("This device already joined the room");
        }
        if(!"LOBBY".equals(game.status)) throw new LobbyJoinConflictException("This room is no longer accepting players");
        Team team=game.teams.stream().filter(item->item.id.equals(request.teamId())).findFirst()
                .orElseThrow(()->new IllegalArgumentException("unknown team"));
        if(team.computerControlled) throw new IllegalArgumentException("computer-controlled teams cannot be joined");
        int seat=-1;
        for(int i=0;i<team.participantCapacity && i<team.participants.size();i++)
            if(team.participants.get(i)==null || team.participants.get(i).isBlank()) { seat=i; break; }
        if(seat<0) throw new LobbyJoinConflictException("That team is full; choose another team");
        if(device==null) {
            device=new Device(deviceId,"접속 기기 "+(game.deviceRoster.size()+1),null,null,false);
            game.deviceRoster.add(device);
        }
        team.participants.set(seat,name);
        device.teamId=team.id;
        device.participantIndex=seat;
        if(game.getLobbyFull()) {
            game.status="PLAYING";
            game.activeTeam=0;
            game.teams.get(0).participantIndex=0;
            game.activeParticipant=game.teams.get(0).participants.get(0);
            if(game.determineTeamOrderOnStart) startTeamOrder(game);
        }
        game.version++;
        games.save(game);
        return stateForDevice(game,deviceId);
    }
    /** Assigns a tournament participant to the fixed seat authorized by TournamentService. */
    public GameState joinTournamentParticipant(String id,String deviceId,String teamId,String displayName) {
        validateDeviceId(deviceId);
        var tournamentIdentity=games.findTournamentGameIdentityByPublicId(id);
        if(tournamentIdentity==null)
            throw new LobbyJoinConflictException("Tournament admission requires a tournament game");
        GameState game=games.mutateTournamentGame(tournamentIdentity.challengeId(),id,latest->{
            ensureRoster(latest);
            if(!"T1".equals(teamId) && !"T2".equals(teamId))
                throw new IllegalArgumentException("tournament participant team is invalid");
            Team team=latest.teams.stream().filter(candidate->teamId.equals(candidate.id)).findFirst()
                    .orElseThrow(()->new LobbyJoinConflictException("Tournament seat does not exist"));
            if(team.participantCapacity!=1 || team.participants==null || team.participants.size()!=1
                    || !Objects.equals(team.participants.get(0),displayName))
                throw new LobbyJoinConflictException("Tournament participant does not match the fixed seat");
            Device device=findDevice(latest,deviceId);
            if(device!=null && device.teamId!=null) {
                if(teamId.equals(device.teamId) && Integer.valueOf(0).equals(device.participantIndex))
                    return latest;
                throw new LobbyJoinConflictException("This device is already assigned to another participant");
            }
            Device currentDevice=device;
            boolean occupied=latest.deviceRoster.stream().anyMatch(other->other!=currentDevice
                    && teamId.equals(other.teamId) && Integer.valueOf(0).equals(other.participantIndex));
            if(occupied) throw new LobbyJoinConflictException("This tournament seat is already assigned to another device");
            if(device==null) {
                device=new Device(deviceId,"접속 기기 "+(latest.deviceRoster.size()+1),null,null,false);
                latest.deviceRoster.add(device);
            }
            device.teamId=teamId;
            device.participantIndex=0;
            latest.version++;
            return latest;
        });
        return stateForDevice(game,deviceId);
    }
    /** Claims the server-assigned A/B seat of one active bracket match under its durable match lock. */
    public GameState joinTournamentBracketParticipant(String bracketMatchId, String publicGameId,
            String deviceId, String teamId, String displayName) {
        validateDeviceId(deviceId);
        UUID matchUuid;
        try {
            matchUuid = UUID.fromString(bracketMatchId);
            if (!matchUuid.toString().equals(bracketMatchId)) throw new IllegalArgumentException("non-canonical UUID");
        } catch (RuntimeException invalid) {
            throw new LobbyJoinConflictException("Tournament bracket match is invalid");
        }
        GameState game;
        try {
            game = games.mutateTournamentBracketGame(matchUuid, publicGameId, latest -> {
                ensureRoster(latest);
                if (!"PLAYING".equals(latest.status))
                    throw new LobbyJoinConflictException("Tournament bracket game is no longer accepting participants");
                if (!"T1".equals(teamId) && !"T2".equals(teamId))
                    throw new LobbyJoinConflictException("Tournament bracket seat is invalid");
                Team team = latest.teams.stream().filter(candidate -> teamId.equals(candidate.id)).findFirst()
                        .orElseThrow(() -> new LobbyJoinConflictException("Tournament bracket seat does not exist"));
                if (team.participantCapacity != 1 || team.participants == null || team.participants.size() != 1
                        || !Objects.equals(team.participants.get(0), displayName))
                    throw new LobbyJoinConflictException("Tournament participant does not match the fixed bracket seat");
                Device device = findDevice(latest, deviceId);
                if (device != null && device.teamId != null) {
                    if (teamId.equals(device.teamId) && Integer.valueOf(0).equals(device.participantIndex)) return latest;
                    throw new LobbyJoinConflictException("This device is already assigned to another participant");
                }
                Device currentDevice = device;
                if (latest.deviceRoster.stream().anyMatch(other -> other != currentDevice
                        && teamId.equals(other.teamId) && Integer.valueOf(0).equals(other.participantIndex)))
                    throw new LobbyJoinConflictException("This tournament bracket seat is already assigned to another device");
                if (device == null) {
                    device = new Device(deviceId, "접속 기기 " + (latest.deviceRoster.size() + 1), null, null, false);
                    latest.deviceRoster.add(device);
                }
                device.teamId = teamId;
                device.participantIndex = 0;
                latest.version++;
                return latest;
            });
        } catch (NoSuchElementException inactiveOrMismatchedMatch) {
            throw new LobbyJoinConflictException("Tournament bracket match is no longer accepting participants");
        }
        return stateForDevice(game, deviceId);
    }
    private void startTeamOrder(GameState game) {
        game.determiningTeamOrder=true;
        game.turnNo=0;
        game.canThrow=false;
        game.teamOrderGroups.clear();
        game.teamOrderGroups.add(new ArrayList<>());
        for(int i=0;i<game.teams.size();i++) game.teamOrderGroups.get(0).add(i);
        game.teamOrderRoundResultsByInputIndex.clear();
        for(int i=0;i<game.teams.size();i++) game.teamOrderRoundResultsByInputIndex.add(null);
    }
    public synchronized GameState assignDevice(String id,String targetDeviceId,String callerDeviceId,DeviceAssignmentRequest assignment) {
        validateDeviceId(targetDeviceId); validateDeviceId(callerDeviceId);
        GameState game=games.findById(id); ensureRoster(game);
        if("LOBBY".equals(game.status)) throw new LobbyJoinConflictException("Players must join by choosing a team and name");
        Device caller=findDevice(game,callerDeviceId);
        if(caller==null || !caller.isHost) throw new DeviceAuthorizationException("host device required");
        Device target=findDevice(game,targetDeviceId);
        if(target==null) throw new IllegalArgumentException("unknown device");
        if(assignment==null) {
            if(target.isHost) throw new IllegalArgumentException("host device must remain assigned");
            target.teamId=null; target.participantIndex=null;
        } else {
            if(assignment.teamId()==null || assignment.participantIndex()==null) throw new IllegalArgumentException("teamId and participantIndex are required");
            Team team=game.teams.stream().filter(candidate->candidate.id.equals(assignment.teamId())).findFirst()
                    .orElseThrow(()->new IllegalArgumentException("unknown team"));
            int participantIndex=assignment.participantIndex();
            if(team.computerControlled) throw new IllegalArgumentException("computer-controlled teams cannot be assigned");
            if(participantIndex<0 || participantIndex>=team.participants.size()) throw new IllegalArgumentException("unknown participant");
            boolean occupied=game.deviceRoster.stream().anyMatch(device->device!=target && team.id.equals(device.teamId)
                    && Objects.equals(device.participantIndex,participantIndex));
            if(occupied) throw new IllegalArgumentException("participant is already assigned to a device");
            target.teamId=team.id; target.participantIndex=participantIndex;
        }
        games.save(game); return stateForDevice(game,callerDeviceId);
    }
    public GameState stateForDevice(GameState source,String deviceId) {
        validateDeviceId(deviceId);
        try {
            GameState view=json.readValue(json.writeValueAsString(source),GameState.class);
            redactRoster(view.deviceRoster,deviceId);
            return view;
        } catch(tools.jackson.core.JacksonException error) { throw new IllegalStateException("Could not prepare game response",error); }
    }
    private void redactRoster(List<Device> roster,String deviceId) {
        if(roster==null) return;
        if(isHost(roster,deviceId)) return;
        for(Device device:roster) {
            boolean current=deviceId.equals(device.deviceId);
            if(!current) device.deviceId=null;
            device.isCurrentDevice=current;
        }
    }
    private boolean isHost(List<Device> roster,String deviceId) {
        return roster!=null && roster.stream().anyMatch(device->deviceId.equals(device.deviceId) && device.isHost);
    }
    private Object redactCommandResponse(Object response,String deviceId,boolean host) {
        try {
            tools.jackson.databind.JsonNode root=response instanceof tools.jackson.databind.JsonNode node
                    ? node.deepCopy() : json.readTree(json.writeValueAsString(response));
            redactRosterNodes(root,deviceId,host);
            return root;
        } catch(tools.jackson.core.JacksonException error) { throw new IllegalStateException("Could not prepare command response",error); }
    }
    private void redactRosterNodes(tools.jackson.databind.JsonNode node,String deviceId,boolean host) {
        if(node instanceof tools.jackson.databind.node.ObjectNode object) {
            tools.jackson.databind.JsonNode roster=object.get("deviceRoster");
            if(roster instanceof tools.jackson.databind.node.ArrayNode devices) {
                if(!host) for(tools.jackson.databind.JsonNode entry:devices) if(entry instanceof tools.jackson.databind.node.ObjectNode device) {
                    boolean current=deviceId.equals(device.path("deviceId").asString(null));
                    if(!current) device.putNull("deviceId");
                    device.put("isCurrentDevice",current);
                }
            }
            object.properties().forEach(entry->redactRosterNodes(entry.getValue(),deviceId,host));
        } else if(node instanceof tools.jackson.databind.node.ArrayNode array) {
            array.forEach(child->redactRosterNodes(child,deviceId,host));
        }
    }
    private void ensureRoster(GameState game) { if(game.deviceRoster==null) game.deviceRoster=new ArrayList<>(); }
    private Device findDevice(GameState game,String deviceId) {
        if(game.deviceRoster==null) return null;
        return game.deviceRoster.stream().filter(device->deviceId.equals(device.deviceId)).findFirst().orElse(null);
    }
    private void validateDeviceId(String deviceId) {
        try { UUID.fromString(deviceId); }
        catch(RuntimeException error) { throw new IllegalArgumentException("X-Yutmaru-Device-Id must be a UUID"); }
    }
    private void requireDeviceTurn(GameState game,String deviceId) {
        if("LOBBY".equals(game.status)) throw new LobbyJoinConflictException("The room is waiting for players");
        validateDeviceId(deviceId);
        Device device=findDevice(game,deviceId);
        if(device==null || device.teamId==null || device.participantIndex==null) throw new DeviceAuthorizationException("device is not assigned to a participant");
        int teamIndex=game.activeTeam;
        int participantIndex;
        if(game.determiningTeamOrder) {
            if(game.teamOrderGroups.isEmpty() || game.teamOrderGroups.get(0).isEmpty()) throw new DeviceAuthorizationException("no active team captain");
            List<Integer> group=game.teamOrderGroups.get(0);
            teamIndex=group.get(Math.min(game.teamOrderCursor,group.size()-1));
            participantIndex=0;
        } else {
            if(teamIndex<0 || teamIndex>=game.teams.size()) throw new DeviceAuthorizationException("no active participant");
            participantIndex=game.teams.get(teamIndex).participantIndex;
        }
        Team active=game.teams.get(teamIndex);
        if(active.computerControlled || !active.id.equals(device.teamId) || participantIndex!=device.participantIndex
                || (!game.determiningTeamOrder && !Objects.equals(game.activeParticipant,active.participants.get(participantIndex))))
            throw new DeviceAuthorizationException("device is not assigned to the active participant");
    }
    private void advanceComputerOneCommand(GameState game) {
        if(game.determiningTeamOrder) {
            roll(game.id);
            return;
        }
        if(game.canThrow && game.selectedResult==null) {
            roll(game.id);
            return;
        }
        if(game.selectedResult==null) {
            ThrowResult result=chooseComputerResult(game);
            select(game.id,result.name());
            return;
        }
        List<Map<String,Object>> candidates;
        try { candidates=moves(game.id,game.selectedResult.name()); }
        catch(IllegalStateException ex) {
            if(!"no legal moves are available".equals(ex.getMessage())) throw ex;
            consumeComputerPass(game.id);
            return;
        }
        Map<String,Object> choice=chooseComputerMove(game,candidates);
        move(game.id,new MoveRequest((String)choice.get("pieceId"),(Integer)choice.get("destination")));
    }
    private void consumeComputerPass(String id) {
        GameState game=games.findById(id);
        if(game.selectedResult==null) throw new IllegalStateException("select a result before passing");
        computerPlans.remove(id);
        consume(game);
        game.extraThrowReason=null;
        if(!game.pendingResults.isEmpty()) game.canThrow=false;
        else advance(game);
        game.version++;
        games.save(game);
    }
    private ThrowResult chooseComputerResult(GameState game) {
        if(game.pendingResults.isEmpty()) throw new IllegalStateException("computer team has no pending result to select");
        ComputerSequenceNode best=bestComputerResultSequence(game);
        computerPlans.put(game.id,new ComputerPlan(best.firstResult,best.firstPieceId,best.firstDestination,
                computerSequenceStateKey(game)));
        return best.firstResult;
    }
    private ComputerSequenceNode bestComputerResultSequence(GameState game) {
        if(game.pendingResults.size()>COMPUTER_EXACT_PENDING_RESULT_LIMIT)
            return greedyComputerResultSequence(game);
        List<ComputerSequenceNode> beam=List.of(new ComputerSequenceNode(copyForAnalysis(game),0,null,null,0));
        List<ComputerSequenceNode> completed=new ArrayList<>();
        while(!beam.isEmpty()) {
            List<ComputerSequenceNode> expanded=new ArrayList<>();
            for(ComputerSequenceNode node:beam) {
                if(node.game.pendingResults.isEmpty() || !"PLAYING".equals(node.game.status)
                        || node.game.teams.get(game.activeTeam).rank!=0) {
                    completed.add(node);
                    continue;
                }
                if(node.game.pendingResults.size()>COMPUTER_EXACT_PENDING_RESULT_LIMIT) {
                    completed.add(greedyComputerResultSequence(node.game,node));
                    continue;
                }
                Set<ThrowResult> examined=new LinkedHashSet<>();
                for(ThrowView pending:node.game.pendingResults) {
                    ThrowResult result=pending.result();
                    if(!examined.add(result)) continue;
                    List<Map<String,Object>> candidates=movesForSequence(node.game,game.activeTeam,result);
                    if(candidates.isEmpty()) {
                        GameState after=copyForAnalysis(node.game);
                        after.selectedResult=result;
                        consume(after);
                        ThrowResult firstResult=node.firstResult==null?result:node.firstResult;
                        String firstPieceId=node.firstPieceId==null?"PASS_RESULT":node.firstPieceId;
                        int firstDestination=node.firstResult==null?0:node.firstDestination;
                        expanded.add(new ComputerSequenceNode(after,node.tacticalScore,firstResult,firstPieceId,firstDestination));
                        continue;
                    }
                    for(Map<String,Object> candidate:candidates)
                        for(int destination:legalDestinations(candidate)) {
                            GameState after=copyForAnalysis(node.game);
                            boolean spend="SPEND_BACK_DO".equals(candidate.get("pieceId"));
                            if(!spend) {
                                applyComputerAction(after,game.activeTeam,candidate,destination,result);
                                applyCaptures(after,game.activeTeam,destination,Boolean.TRUE.equals(candidate.get("finishes")));
                            }
                            after.selectedResult=result;
                            consume(after);
                            long actionScore=spend?0:computerDestinationScore(node.game,game.activeTeam,candidate,destination,result,false);
                            ThrowResult firstResult=node.firstResult==null?result:node.firstResult;
                            String firstPieceId=node.firstPieceId==null?(String)candidate.get("pieceId"):node.firstPieceId;
                            int firstDestination=node.firstResult==null?destination:node.firstDestination;
                            expanded.add(new ComputerSequenceNode(after,node.tacticalScore+actionScore,
                                    firstResult,firstPieceId,firstDestination));
                        }
                }
            }
            if(expanded.isEmpty()) break;
            expanded.sort(Comparator.comparingLong(this::computerSequenceBeamScore).reversed());
            LinkedHashMap<String,ComputerSequenceNode> unique=new LinkedHashMap<>();
            for(ComputerSequenceNode node:expanded) {
                unique.putIfAbsent(computerSequenceStateKey(node.game),node);
                if(unique.size()>=COMPUTER_RESULT_SEARCH_BEAM_WIDTH) break;
            }
            beam=List.copyOf(unique.values());
        }
        return completed.stream().max(Comparator.comparingLong(this::computerSequenceFinalScore))
                .orElseThrow(()->new IllegalStateException("computer team has no complete pending-result sequence"));
    }
    private ComputerSequenceNode greedyComputerResultSequence(GameState source) {
        return greedyComputerResultSequence(source,new ComputerSequenceNode(copyForAnalysis(source),0,null,null,0));
    }
    private ComputerSequenceNode greedyComputerResultSequence(GameState source,ComputerSequenceNode prefix) {
        GameState state=copyForAnalysis(source);
        long score=prefix.tacticalScore;
        ThrowResult firstResult=prefix.firstResult;
        String firstPieceId=prefix.firstPieceId;
        int firstDestination=prefix.firstDestination;
        while(!state.pendingResults.isEmpty() && "PLAYING".equals(state.status)
                && state.teams.get(state.activeTeam).rank==0) {
            ThrowResult bestResult=null;
            Map<String,Object> bestCandidate=null;
            int bestDestination=0;
            long bestScore=Long.MIN_VALUE;
            Set<ThrowResult> examined=new LinkedHashSet<>();
            for(ThrowView pending:state.pendingResults) {
                ThrowResult result=pending.result();
                if(!examined.add(result)) continue;
                for(Map<String,Object> candidate:movesForSequence(state,state.activeTeam,result))
                    for(int destination:legalDestinations(candidate)) {
                        long candidateScore="SPEND_BACK_DO".equals(candidate.get("pieceId"))?0:
                                computerDestinationScore(state,state.activeTeam,candidate,destination,result,false);
                        if(bestResult==null || candidateScore>bestScore) {
                            bestResult=result; bestCandidate=candidate; bestDestination=destination; bestScore=candidateScore;
                        }
                    }
                if(bestResult==null) bestResult=result;
            }
            if(bestResult==null) break;
            if(firstResult==null) {
                firstResult=bestResult;
                firstPieceId=bestCandidate==null?"PASS_RESULT":(String)bestCandidate.get("pieceId");
                firstDestination=bestCandidate==null?0:bestDestination;
            }
            state.selectedResult=bestResult;
            if(bestCandidate!=null && !"SPEND_BACK_DO".equals(bestCandidate.get("pieceId"))) {
                applyComputerAction(state,state.activeTeam,bestCandidate,bestDestination,bestResult);
                applyCaptures(state,state.activeTeam,bestDestination,Boolean.TRUE.equals(bestCandidate.get("finishes")));
                score+=bestScore;
            }
            consume(state);
        }
        return new ComputerSequenceNode(state,score,firstResult,firstPieceId,firstDestination);
    }
    private long computerSequenceFinalScore(ComputerSequenceNode node) {
        int teamIndex=node.game.activeTeam;
        long exposure=captureExposureExpectedProgressLoss(node.game,teamIndex);
        return node.tacticalScore-exposure*computerRiskPermille(node.game,teamIndex)/1_000L;
    }
    private long computerSequenceBeamScore(ComputerSequenceNode node) {
        int teamIndex=node.game.activeTeam;
        return node.tacticalScore-computerSequenceExposureHeuristic(node.game,teamIndex)
                *computerRiskPermille(node.game,teamIndex)/1_000L;
    }
    private long computerSequenceExposureHeuristic(GameState game,int protectedTeam) {
        long estimatedLoss=0;
        Set<Integer> targetPositions=new LinkedHashSet<>();
        for(Piece piece:game.teams.get(protectedTeam).pieces)
            if(!piece.finished&&piece.position>=0) targetPositions.add(piece.position);
        for(int targetPosition:targetPositions) {
            long stackLoss=0;
            for(Piece member:game.teams.get(protectedTeam).pieces)
                if(!member.finished&&member.position==targetPosition)
                    stackLoss+=COMPUTER_CAPTURE_REENTRY_COST
                            +(long)pieceProgress(member.position)*COMPUTER_CAPTURE_PROGRESS_LOSS_PER_STEP;
            int closest=1_000;
            for(int opponent=0;opponent<game.teams.size();opponent++) if(opponent!=protectedTeam&&game.teams.get(opponent).rank==0)
                for(Piece hunter:game.teams.get(opponent).pieces) if(!hunter.finished&&hunter.position>=0)
                    closest=Math.min(closest,forwardDistance(hunter.position,targetPosition));
            if(closest<=3) estimatedLoss+=stackLoss*(4-closest)*100L/1_000L;
        }
        return estimatedLoss;
    }
    private List<Map<String,Object>> movesForSequence(GameState game,int teamIndex,ThrowResult result) {
        try { return movesForTeamResult(game,teamIndex,result); }
        catch(IllegalStateException ex) {
            if("no legal moves are available".equals(ex.getMessage())) return List.of();
            throw ex;
        }
    }
    private String computerSequenceStateKey(GameState game) {
        StringBuilder key=new StringBuilder();
        for(Team team:game.teams) {
            key.append(team.rank).append(':');
            for(Piece piece:team.pieces) {
                key.append(piece.finished?'F':piece.position).append('[');
                for(int step:piece.trail) key.append(step).append(',');
                key.append(']');
            }
            key.append(';');
        }
        game.pendingResults.stream().map(ThrowView::result).map(Enum::name).sorted()
                .forEach(result->key.append(result).append(','));
        return key.toString();
    }
    private static final class ComputerSequenceNode {
        private final GameState game;
        private final long tacticalScore;
        private final ThrowResult firstResult;
        private final String firstPieceId;
        private final int firstDestination;
        private ComputerSequenceNode(GameState game,long tacticalScore,ThrowResult firstResult,
                                     String firstPieceId,int firstDestination) {
            this.game=game; this.tacticalScore=tacticalScore; this.firstResult=firstResult;
            this.firstPieceId=firstPieceId; this.firstDestination=firstDestination;
        }
    }
    private record ComputerPlan(ThrowResult result,String pieceId,int destination,String stateKey) {}
    private long computerMoveScore(GameState game,int teamIndex,Map<String,Object> candidate,ThrowResult result) {
        long best=Long.MIN_VALUE;
        for(int destination:legalDestinations(candidate))
            best=Math.max(best,computerMoveScore(game,teamIndex,candidate,destination,result));
        return best;
    }
    private long computerMoveScore(GameState game,int teamIndex,Map<String,Object> candidate,int destination,ThrowResult result) {
        long score=computerDestinationScore(game,teamIndex,candidate,destination,result);
        GameState after=copyForAnalysis(game);
        boolean spend="SPEND_BACK_DO".equals(candidate.get("pieceId"));
        if(!spend) {
            applyComputerAction(after,teamIndex,candidate,destination,result);
            applyCaptures(after,teamIndex,destination,Boolean.TRUE.equals(candidate.get("finishes")));
        }
        removePendingResult(after,result);
        if(after.teams.get(teamIndex).rank!=0 || !"PLAYING".equals(after.status)) return score;
        long next=bestPendingResultScore(after,teamIndex);
        return score+(next*65L/100L);
    }
    private long bestPendingResultScore(GameState game,int teamIndex) {
        long best=0;
        Set<ThrowResult> examined=new LinkedHashSet<>();
        for(ThrowView pending:game.pendingResults) {
            ThrowResult result=pending.result();
            if(!examined.add(result)) continue;
            for(Map<String,Object> candidate:movesForTeamResult(game,teamIndex,result))
                for(int destination:legalDestinations(candidate))
                    best=Math.max(best,computerDestinationScore(game,teamIndex,candidate,destination,result));
        }
        return best;
    }
    private Map<String,Object> chooseComputerMove(GameState game,List<Map<String,Object>> candidates) {
        ComputerPlan plan=computerPlans.get(game.id);
        if(plan!=null&&plan.result()==game.selectedResult&&plan.stateKey().equals(computerSequenceStateKey(game))) {
            for(Map<String,Object> candidate:candidates)
                if(Objects.equals(candidate.get("pieceId"),plan.pieceId())&&legalDestinations(candidate).contains(plan.destination())) {
                    computerPlans.remove(game.id);
                    Map<String,Object> selected=new LinkedHashMap<>(candidate);
                    selected.put("destination",plan.destination());
                    return selected;
                }
        }
        if(plan!=null) computerPlans.remove(game.id);
        Map<String,Object> best=null;
        int bestDestination=0;
        long bestScore=Long.MIN_VALUE;
        for(Map<String,Object> candidate:candidates) for(int destination:legalDestinations(candidate)) {
            long score=computerMoveScore(game,game.activeTeam,candidate,destination,game.selectedResult);
            if(best==null || score>bestScore) { best=candidate; bestDestination=destination; bestScore=score; }
        }
        if(best==null) throw new IllegalStateException("computer team has no legal move");
        Map<String,Object> selected=new LinkedHashMap<>(best);
        selected.put("destination",bestDestination);
        return selected;
    }
    private List<Integer> legalDestinations(Map<String,Object> candidate) {
        Object destinations=candidate.get("destinations");
        if(destinations instanceof List<?> list) return list.stream().map(value->((Number)value).intValue()).toList();
        return List.of((Integer)candidate.get("destination"));
    }
    private long computerDestinationScore(GameState game,int teamIndex,Map<String,Object> candidate,int destination,ThrowResult result) {
        return computerDestinationScore(game,teamIndex,candidate,destination,result,true);
    }
    private long computerDestinationScore(GameState game,int teamIndex,Map<String,Object> candidate,int destination,
                                          ThrowResult result,boolean includeExposureRisk) {
        if("SPEND_BACK_DO".equals(candidate.get("pieceId"))) return 0;
        Object captureMapValue=candidate.get("captureCountsByDestination");
        int captures=0;
        if(captureMapValue instanceof Map<?,?> captureMap) {
            Object count=captureMap.get(destination);
            if(count instanceof Number number) captures=number.intValue();
        } else if(candidate.get("captureCount") instanceof Number number) captures=number.intValue();
        int from=(Integer)candidate.get("from");
        int pieceCount=(Integer)candidate.get("pieceCount");
        boolean finishes=Boolean.TRUE.equals(candidate.get("finishes"));
        GameState after=copyForAnalysis(game);
        applyComputerAction(after,teamIndex,candidate,destination,result);
        long progress=0;
        if(finishes) progress=1_000_000L*pieceCount;
        else {
            int afterProgress=pieceProgress(destination);
            int beforeProgress=from<0?0:pieceProgress(from);
            progress=(long)(afterProgress-beforeProgress)*COMPUTER_PROGRESS_VALUE*pieceCount
                    *computerProgressPermille(game,teamIndex)/1000L;
        }
        int joined=finishes?0:Math.max(0,countPiecesAt(after,teamIndex,destination)-pieceCount);
        long stackValue=(long)Math.max(0,pieceCount-1)*160L+(long)joined*260L;
        applyCaptures(after,teamIndex,destination,finishes);
        long riskExpectedLoss=includeExposureRisk?captureExposureExpectedProgressLoss(after,teamIndex):0;
        long captureValue=computerCaptureValue(game,teamIndex,destination,captures,finishes);
        long captureContinuation=computerCaptureContinuationValue(game,teamIndex,destination,captures,result,finishes);
        long captureOpportunity=computerCaptureOpportunityValue(game,teamIndex,result);
        long missedCapture=Math.max(0,captureOpportunity-captureValue-captureContinuation)
                *COMPUTER_MISSED_CAPTURE_PENALTY_PERMILLE/1000L;
        long pursuitValue=computerPursuitValue(game,teamIndex,from,destination,result,finishes);
        int riskPermille=includeExposureRisk?computerRiskPermille(after,teamIndex):0;
        long riskCost=riskExpectedLoss*riskPermille/1_000L;
        long spreadCost=includeExposureRisk?computerUnproductiveSpreadCost(game,teamIndex,candidate,destination,captures,finishes,
                riskExpectedLoss,riskPermille):0;
        return progress+captureValue+captureContinuation+stackValue+pursuitValue-riskCost-spreadCost-missedCapture;
    }
    private long computerUnproductiveSpreadCost(GameState before,int teamIndex,Map<String,Object> candidate,
            int destination,int captures,boolean finishes,long riskExpectedLoss,int riskPermille) {
        if(finishes||captures>0||destination<0||((Number)candidate.get("from")).intValue()>=0
                ||countPiecesAt(before,teamIndex,destination)>0||riskExpectedLoss<=0) return 0;
        Team team=before.teams.get(teamIndex);
        boolean hasTrackPiece=team.pieces.stream().anyMatch(piece->!piece.finished&&piece.position>=0);
        if(!hasTrackPiece) return 0;
        long priorRisk=captureExposureExpectedProgressLoss(before,teamIndex);
        long addedRisk=Math.max(0,riskExpectedLoss-priorRisk)*riskPermille/1_000L;
        if(addedRisk<=0) return 0;
        // Starting another singleton is allowed, but when it adds measurable capture exposure
        // it pays a small surcharge. Captures and finishes bypass this so tactical play wins.
        return Math.min(2_500L,addedRisk/5);
    }
    private long computerCaptureValue(GameState game,int movingTeam,int destination,int expectedCaptures,boolean finishes) {
        if(finishes || expectedCaptures<=0) return 0;
        long value=0;
        int counted=0;
        for(int teamIndex=0;teamIndex<game.teams.size() && counted<expectedCaptures;teamIndex++) if(teamIndex!=movingTeam)
            for(Piece piece:game.teams.get(teamIndex).pieces) if(!piece.finished && piece.position==destination) {
                double urgency=computerCaptureUrgency(game,movingTeam,teamIndex,piece);
                long imminentFinish=teamPiecesRemaining(game,teamIndex)==1?8_000L:0;
                value+=Math.round((COMPUTER_CAPTURE_BASE_VALUE+(long)pieceProgress(piece.position)*COMPUTER_CAPTURE_PROGRESS_VALUE)
                        *urgency)+imminentFinish;
                counted++;
                if(counted>=expectedCaptures) break;
            }
        return value;
    }
    private long computerCaptureContinuationValue(GameState game,int teamIndex,int destination,int captures,ThrowResult result,boolean finishes) {
        if(finishes || captures<=0 || result==ThrowResult.YUT || result==ThrowResult.MO
                || game.teams.get(teamIndex).rank!=0) return 0;
        return COMPUTER_CAPTURE_CONTINUATION_VALUE;
    }
    private long computerCaptureOpportunityValue(GameState game,int teamIndex,ThrowResult result) {
        long best=0;
        for(Map<String,Object> candidate:movesForTeamResult(game,teamIndex,result))
            for(int destination:legalDestinations(candidate)) {
                int captures=countCapturableOpponents(game,teamIndex,destination);
                boolean finishes=Boolean.TRUE.equals(candidate.get("finishes"));
                long value=computerCaptureValue(game,teamIndex,destination,captures,finishes)
                        +computerCaptureContinuationValue(game,teamIndex,destination,captures,result,finishes);
                best=Math.max(best,value);
            }
        return best;
    }
    private int pieceProgress(int position) {
        if(position<0) return 0;
        return Math.max(0,20-distanceToFinish(position));
    }
    private int distanceToFinish(int position) {
        Integer cached=computerDistanceCache.get(position);
        if(cached!=null) return cached;
        int[] distances=new int[29];
        Arrays.fill(distances,1_000);
        for(int pass=0;pass<30;pass++) {
            boolean changed=false;
            for(int current=0;current<distances.length;current++) for(ThrowResult result:List.of(
                    ThrowResult.DO,ThrowResult.GAE,ThrowResult.GEOL,ThrowResult.YUT,ThrowResult.MO)) {
                BoardEngine.Step step=BoardEngine.move(current,result);
                int distance=1+(step.finished()?0:distances[step.position()]);
                if(distance<distances[current]) { distances[current]=distance; changed=true; }
            }
            if(!changed) break;
        }
        for(int current=0;current<distances.length;current++) computerDistanceCache.put(current,distances[current]);
        return computerDistanceCache.getOrDefault(position,1_000);
    }
    private int forwardDistance(int start,int target) {
        if(start==target) return 0;
        long key=(long)start*29+target;
        Integer cached=computerRouteDistanceCache.get(key);
        if(cached!=null) return cached;
        int[] distances=new int[29];
        Arrays.fill(distances,1_000);
        distances[start]=0;
        for(int pass=0;pass<30;pass++) {
            boolean changed=false;
            for(int current=0;current<distances.length;current++) if(distances[current]<1_000)
                for(ThrowResult result:List.of(ThrowResult.DO,ThrowResult.GAE,ThrowResult.GEOL,ThrowResult.YUT,ThrowResult.MO)) {
                    BoardEngine.Step step=BoardEngine.move(current,result);
                    if(step.finished()) continue;
                    int distance=distances[current]+1;
                    if(distance<distances[step.position()]) { distances[step.position()]=distance; changed=true; }
                }
            if(!changed) break;
        }
        for(int position=0;position<distances.length;position++)
            computerRouteDistanceCache.put((long)start*29+position,distances[position]);
        return computerRouteDistanceCache.getOrDefault(key,1_000);
    }
    private long computerPursuitValue(GameState game,int teamIndex,int from,int destination,ThrowResult result,boolean finishes) {
        if(finishes || destination<0) return 0;
        List<Integer> path=result==ThrowResult.BACK_DO?List.of():from<0?BoardEngine.entryPath(result):BoardEngine.forwardPath(from,result);
        List<Piece> opponents=new ArrayList<>();
        for(int index=0;index<game.teams.size();index++) if(index!=teamIndex&&game.teams.get(index).rank==0)
            for(Piece piece:game.teams.get(index).pieces) if(!piece.finished&&piece.position>=0) opponents.add(piece);
        List<Piece> passed=opponents.stream().filter(piece->piece.position!=destination&&path.contains(piece.position)).toList();
        if(!passed.isEmpty()&&hasNonOvertakingAlternative(game,teamIndex,result)) {
            long missed=0;
            for(Piece target:passed) {
                int targetTeam=0;
                while(targetTeam<game.teams.size()&&!game.teams.get(targetTeam).pieces.contains(target)) targetTeam++;
                if(targetTeam<game.teams.size()) {
                    long targetValue=Math.round((COMPUTER_CAPTURE_BASE_VALUE
                            +(long)pieceProgress(target.position)*COMPUTER_CAPTURE_PROGRESS_VALUE)
                            *computerCaptureUrgency(game,teamIndex,targetTeam,target));
                    int distanceBefore=forwardDistance(from<0?0:from,target.position);
                    int distanceAfter=forwardDistance(destination,target.position);
                    int lost=Math.max(0,distanceAfter-distanceBefore);
                    missed+=Math.max(18_000L,targetValue*COMPUTER_MISSED_CAPTURE_PENALTY_PERMILLE/1000L
                            +(long)lost*COMPUTER_CHASE_BONUS_PER_THROW);
                }
            }
            return -missed;
        }
        double urgency=1+Math.max(0,-computerRaceGap(game,teamIndex))*0.8;
        long score=0;
        for(Piece target:opponents) {
            if(passed.contains(target)) continue;
            if(from<0) continue;
            int distanceBefore=forwardDistance(from,target.position);
            int distanceAfter=forwardDistance(destination,target.position);
            if(distanceAfter>=distanceBefore||distanceBefore>=1_000||distanceAfter>=1_000) continue;
            int targetTeam=0;
            while(targetTeam<game.teams.size()&&!game.teams.get(targetTeam).pieces.contains(target)) targetTeam++;
            if(targetTeam>=game.teams.size()) continue;
            double targetPriority=computerCaptureUrgency(game,teamIndex,targetTeam,target);
            score=Math.max(score,Math.min(4_000L,Math.round((distanceBefore-distanceAfter)
                    *COMPUTER_CHASE_BONUS_PER_THROW*urgency*targetPriority)));
        }
        return score;
    }
    private boolean hasNonOvertakingAlternative(GameState game,int teamIndex,ThrowResult result) {
        Set<Integer> opponentPositions=new HashSet<>();
        for(int index=0;index<game.teams.size();index++) if(index!=teamIndex&&game.teams.get(index).rank==0)
            for(Piece piece:game.teams.get(index).pieces) if(!piece.finished&&piece.position>=0) opponentPositions.add(piece.position);
        for(Map<String,Object> candidate:movesForTeamResult(game,teamIndex,result)) {
            if("SPEND_BACK_DO".equals(candidate.get("pieceId"))) continue;
            int from=((Number)candidate.get("from")).intValue();
            for(int destination:legalDestinations(candidate)) {
                List<Integer> route=result==ThrowResult.BACK_DO?List.of():from<0
                        ?BoardEngine.entryPath(result):BoardEngine.forwardPath(from,result);
                if(opponentPositions.stream().noneMatch(position->position!=destination&&route.contains(position))) return true;
            }
        }
        return false;
    }
    private int computerTeamRaceProgress(GameState game,int teamIndex) {
        int progress=0;
        for(Piece piece:game.teams.get(teamIndex).pieces)
            progress+=piece.finished?20:pieceProgress(piece.position);
        return progress;
    }
    private int computerLeadingOpponentProgress(GameState game,int teamIndex) {
        int leader=0;
        for(int index=0;index<game.teams.size();index++) if(index!=teamIndex && game.teams.get(index).rank==0)
            leader=Math.max(leader,computerTeamRaceProgress(game,index));
        return leader;
    }
    private int teamPiecesRemaining(GameState game,int teamIndex) {
        return (int)game.teams.get(teamIndex).pieces.stream().filter(piece->!piece.finished).count();
    }
    private int computerRiskPermille(GameState game,int teamIndex) {
        return (int)Math.round(1_000*(1+Math.max(-0.15,Math.min(0.2,computerRaceGap(game,teamIndex)*0.2))));
    }
    private int computerProgressPermille(GameState game,int teamIndex) {
        double gap=computerRaceGap(game,teamIndex);
        double scale=gap<0?1-Math.min(0.3,-gap*0.3):1+Math.min(0.18,gap*0.18);
        return (int)Math.round(scale*1_000);
    }
    private double computerRaceGap(GameState game,int teamIndex) {
        int own=computerTeamRaceProgress(game,teamIndex);
        int strongest=computerLeadingOpponentProgress(game,teamIndex);
        double capacity=Math.max(1,game.teams.get(teamIndex).pieces.size()*20.0);
        return Math.max(-1,Math.min(1,(own-strongest)/capacity));
    }
    private double computerCaptureUrgency(GameState game,int attacker,int targetTeam,Piece targetPiece) {
        int attackerProgress=computerTeamRaceProgress(game,attacker);
        int targetProgress=computerTeamRaceProgress(game,targetTeam);
        int leaderProgress=0;
        for(int index=0;index<game.teams.size();index++) if(game.teams.get(index).rank==0)
            leaderProgress=Math.max(leaderProgress,computerTeamRaceProgress(game,index));
        double capacity=Math.max(1,game.teams.get(attacker).pieces.size()*20.0);
        double attackerDeficit=Math.max(0,Math.min(1,(leaderProgress-attackerProgress)/capacity));
        double targetLead=Math.max(0,Math.min(1,(targetProgress-attackerProgress)/capacity));
        boolean targetIsLeader=targetProgress>=leaderProgress-1;
        double targetNearFinish=pieceProgress(targetPiece.position)/20.0;
        return 1+0.5*attackerDeficit+0.55*targetLead+targetNearFinish*(targetIsLeader?0.4:0.15);
    }
    private int countPiecesAt(GameState game,int teamIndex,int position) {
        int count=0;
        for(Piece piece:game.teams.get(teamIndex).pieces) if(!piece.finished && piece.position==position) count++;
        return count;
    }
    private long captureExposureExpectedProgressLoss(GameState game,int protectedTeam) {
        if("FINISHED".equals(game.status)) return 0;
        Set<Integer> targetStacks=new LinkedHashSet<>();
        for(Piece piece:game.teams.get(protectedTeam).pieces)
            if(!piece.finished && piece.position>=0) targetStacks.add(piece.position);
        double expectedLossMilliPieces=0;
        for(int targetPosition:targetStacks) {
            List<Piece> exposed=game.teams.get(protectedTeam).pieces.stream()
                    .filter(piece->!piece.finished&&piece.position==targetPosition).toList();
            if(exposed.isEmpty()) continue;
            long lostProgressWeight=0;
            for(Piece piece:exposed) {
                // A captured piece loses both its current race progress and the throws needed
                // to rebuild it. Weight advanced pieces more heavily than pieces near start.
                lostProgressWeight+=COMPUTER_CAPTURE_REENTRY_COST
                        +(long)pieceProgress(piece.position)*COMPUTER_CAPTURE_PROGRESS_LOSS_PER_STEP;
            }
            double stackLossMultiplier=1.0;
            int teamProgress=computerTeamRaceProgress(game,protectedTeam);
            int strongestOpponent=computerLeadingOpponentProgress(game,protectedTeam);
            if(strongestOpponent>teamProgress) stackLossMultiplier+=Math.min(0.25,
                    (strongestOpponent-teamProgress)/(double)Math.max(1,game.teams.get(protectedTeam).pieces.size()*80));
            double expectedLoss=lostProgressWeight*stackLossMultiplier;
            double survival=1;
            for(int offset=1;offset<game.teams.size() && survival>0.001;offset++) {
                int opponent=(protectedTeam+offset)%game.teams.size();
                if(game.teams.get(opponent).rank!=0) continue;
                double hitChance=computerCaptureChance(game,opponent,protectedTeam,targetPosition,1);
                // A stack is one target, but capture resets every member. Charge the full
                // lost progress once for the stack's probability of being caught.
                expectedLossMilliPieces+=survival*hitChance*expectedLoss;
                survival*=1-hitChance;
            }
        }
        return Math.round(expectedLossMilliPieces);
    }
    private double computerCaptureChance(GameState game,int attacker,int protectedTeam,int targetPosition,int bonusRollsRemaining) {
        if(!"PLAYING".equals(game.status) || capturablePieces(game,protectedTeam,targetPosition)==0) return 0;
        Map<ThrowResult,Integer> outcomeCounts=new EnumMap<>(ThrowResult.class);
        for(ThrowClassifier.Combination combination:ThrowClassifier.ALL_16)
            outcomeCounts.merge(ThrowClassifier.classify(combination.faces(),1,game.backDoEnabled),1,Integer::sum);
        double probability=0;
        for(Map.Entry<ThrowResult,Integer> outcome:outcomeCounts.entrySet()) {
            ThrowResult result=outcome.getKey();
            Map<String,Object> bestMove=null;
            int bestDestination=0;
            int bestCaptures=0;
            long bestScore=Long.MIN_VALUE;
            for(Map<String,Object> candidate:movesForTeamResult(game,attacker,result))
                for(int destination:legalDestinations(candidate)) {
                    long score=computerThreatMoveScore(game,attacker,candidate,destination,result);
                    if(score>bestScore) {
                        bestMove=candidate; bestDestination=destination; bestScore=score;
                        bestCaptures=countCapturableOpponents(game,attacker,destination);
                    }
                }
            double hitChance=bestMove!=null && !Boolean.TRUE.equals(bestMove.get("finishes"))
                    && bestDestination==targetPosition?1:0;
            if(hitChance==0 && bonusRollsRemaining>0 && bestMove!=null
                    && (result==ThrowResult.YUT || result==ThrowResult.MO || bestCaptures>0)) {
                GameState after=copyForAnalysis(game);
                applyComputerAction(after,attacker,bestMove,bestDestination,result);
                applyCaptures(after,attacker,bestDestination,Boolean.TRUE.equals(bestMove.get("finishes")));
                after.pendingResults.clear();
                if(after.teams.get(attacker).rank==0 && "PLAYING".equals(after.status))
                    hitChance=computerCaptureChance(after,attacker,protectedTeam,targetPosition,bonusRollsRemaining-1);
            }
            probability+=(outcome.getValue()/16.0)*hitChance;
        }
        return Math.min(1,probability);
    }
    private long computerThreatMoveScore(GameState game,int teamIndex,Map<String,Object> candidate,int destination,ThrowResult result) {
        if("SPEND_BACK_DO".equals(candidate.get("pieceId"))) return Long.MIN_VALUE;
        int from=((Number)candidate.get("from")).intValue();
        int pieceCount=((Number)candidate.get("pieceCount")).intValue();
        boolean finishes=Boolean.TRUE.equals(candidate.get("finishes"));
        long progress=finishes?1_000_000L*pieceCount
                :(long)(pieceProgress(destination)-(from<0?0:pieceProgress(from)))*COMPUTER_PROGRESS_VALUE*pieceCount
                    *computerProgressPermille(game,teamIndex)/1_000L;
        int captures=countCapturableOpponents(game,teamIndex,destination);
        int joined=finishes?0:Math.max(0,countPiecesAt(game,teamIndex,destination)-(from==destination?pieceCount:0));
        long stackValue=(long)Math.max(0,pieceCount-1)*160L+(long)joined*260L;
        long captureValue=computerCaptureValue(game,teamIndex,destination,captures,finishes);
        long captureContinuation=computerCaptureContinuationValue(game,teamIndex,destination,captures,result,finishes);
        long missedCapture=Math.max(0,computerCaptureOpportunityValue(game,teamIndex,result)-captureValue-captureContinuation)
                *COMPUTER_MISSED_CAPTURE_PENALTY_PERMILLE/1000L;
        return progress+captureValue+captureContinuation+stackValue-missedCapture
                +computerPursuitValue(game,teamIndex,from,destination,result,finishes);
    }
    private int capturablePieces(GameState game,int protectedTeam,int destination) {
        if(destination<0) return 0;
        int count=0;
        for(Piece piece:game.teams.get(protectedTeam).pieces)
            if(!piece.finished && piece.position==destination) count++;
        return count;
    }
    private GameState copyForAnalysis(GameState source) {
        GameState copy=new GameState();
        copy.id=source.id; copy.status=source.status; copy.activeTeam=source.activeTeam;
        copy.createdAt=source.createdAt; copy.activeParticipant=source.activeParticipant;
        copy.selectedResult=source.selectedResult;
        copy.backDoEnabled=source.backDoEnabled; copy.noPiecesPolicy=source.noPiecesPolicy;
        copy.startBackDoPolicy=source.startBackDoPolicy; copy.nextRank=source.nextRank;
        copy.pendingResults=new ArrayList<>(source.pendingResults);
        copy.deviceRoster=new ArrayList<>();
        if(source.deviceRoster!=null) for(Device original:source.deviceRoster)
            copy.deviceRoster.add(new Device(original.deviceId,original.label,original.teamId,original.participantIndex,original.isHost));
        for(Team original:source.teams) {
            Team team=new Team(); team.id=original.id; team.name=original.name; team.inputIndex=original.inputIndex;
            team.rank=original.rank; team.captureCount=original.captureCount; team.capturedPieces=original.capturedPieces;
            team.computerControlled=original.computerControlled; team.participantIndex=original.participantIndex;
            team.stackCount=original.stackCount; team.participants=original.participants==null?new ArrayList<>():new ArrayList<>(original.participants);
            for(Piece originalPiece:original.pieces) {
                Piece piece=new Piece(originalPiece.id); piece.position=originalPiece.position; piece.finished=originalPiece.finished;
                piece.trail=new ArrayList<>(originalPiece.trail); team.pieces.add(piece);
            }
            copy.teams.add(team);
        }
        return copy;
    }
    private void applyComputerAction(GameState game,int teamIndex,Map<String,Object> candidate,int destination,ThrowResult result) {
        if("SPEND_BACK_DO".equals(candidate.get("pieceId"))) return;
        Team team=game.teams.get(teamIndex);
        int from=((Number)candidate.get("from")).intValue();
        Object idsValue=candidate.get("pieceIds");
        List<String> ids=idsValue instanceof List<?> values?values.stream().map(String.class::cast).toList():List.of((String)candidate.get("pieceId"));
        boolean finishes=Boolean.TRUE.equals(candidate.get("finishes"));
        List<Integer> traversed=result==ThrowResult.BACK_DO?List.of():from<0
                ?BoardEngine.entryPath(result):BoardEngine.forwardPath(from,result);
        for(Piece piece:team.pieces) if(ids.contains(piece.id)) {
            if(result==ThrowResult.BACK_DO) {
                if(from<0) piece.trail.add(destination); else recordBackward(piece,destination);
                piece.position=destination;
            } else {
                piece.trail.addAll(traversed);
                if(finishes) { piece.finished=true; piece.position=-2; }
                else piece.position=destination;
            }
        }
        if(finishes && team.pieces.stream().allMatch(piece->piece.finished)) {
            team.rank=game.nextRank++;
            List<Team> remaining=game.teams.stream().filter(other->other.rank==0).toList();
            if(remaining.size()==1) { remaining.get(0).rank=game.nextRank++; game.status="FINISHED"; }
        }
    }
    private void applyCaptures(GameState game,int movingTeam,int destination,boolean finishes) {
        if(finishes || destination<0) return;
        for(int teamIndex=0;teamIndex<game.teams.size();teamIndex++) if(teamIndex!=movingTeam)
            for(Piece piece:game.teams.get(teamIndex).pieces) if(!piece.finished && piece.position==destination) {
                piece.position=-1; piece.trail.clear();
            }
    }
    public synchronized Object commandRoll(String id, GameCommandHeaders headers) {
        throw new DeviceAuthorizationException("requesting device id is required");
    }
    public synchronized Object commandSelect(String id, String value, GameCommandHeaders headers) {
        throw new DeviceAuthorizationException("requesting device id is required");
    }
    public synchronized Object commandMove(String id, MoveRequest request, GameCommandHeaders headers) {
        throw new DeviceAuthorizationException("requesting device id is required");
    }
    public synchronized Object commandRoll(String id,String deviceId,GameCommandHeaders headers) {
        Object response=executeAuthorizedCommand(id,deviceId,headers,"THROW", "", () -> roll(id));
        return redactCommandResponse(response,deviceId,isHost(games.findById(id).deviceRoster,deviceId));
    }
    public synchronized Object commandSelect(String id,String deviceId,String value,GameCommandHeaders headers) {
        String normalized=value==null?"":value.trim().toUpperCase(Locale.ROOT);
        Object response=executeAuthorizedCommand(id,deviceId,headers,"SELECT", normalized, () -> select(id,value));
        return redactCommandResponse(response,deviceId,isHost(games.findById(id).deviceRoster,deviceId));
    }
    public synchronized Object commandMove(String id,String deviceId,MoveRequest request,GameCommandHeaders headers) {
        String normalized=request.pieceId().length()+":"+request.pieceId()+":"+request.destination();
        Object response=executeAuthorizedCommand(id,deviceId,headers,"MOVE",normalized, () -> move(id,request));
        return redactCommandResponse(response,deviceId,isHost(games.findById(id).deviceRoster,deviceId));
    }
    private Object executeAuthorizedCommand(String id,String deviceId,GameCommandHeaders headers,String operation,String input,Supplier<Object> action) {
        String requestId=headers==null?UUID.randomUUID().toString():headers.idempotencyKey();
        byte[] commandId=requestId.getBytes(StandardCharsets.US_ASCII);
        byte[] requestHash=sha256(id+"\n"+deviceId+"\n"+operation+"\n"+input);
        try {
            Supplier<Object> authorizedAction=()-> {
                requireDeviceTurn(games.findById(id),deviceId);
                return action.get();
            };
            GameRepository.TournamentBracketGameIdentity bracketIdentity =
                    games.findTournamentBracketGameIdentityByPublicId(id);
            if (bracketIdentity != null) {
                return games.executeTournamentBracketCommand(bracketIdentity.bracketMatchId(), id, commandId,
                        requestHash, headers==null?-1:headers.expectedVersion(), operation, input, authorizedAction);
            }
            return games.executeCommand(id,commandId,requestHash,headers==null?-1:headers.expectedVersion(),
                    operation,input,authorizedAction);
        } catch(GameCommandConflictException conflict) {
            try { requireDeviceTurn(games.findById(id),deviceId); }
            catch(DeviceAuthorizationException unauthorized) { throw unauthorized; }
            throw conflict;
        }
    }
    private byte[] sha256(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch(NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 is unavailable",ex); }
    }
    public synchronized RollResponse roll(String id) {
        GameState g=games.findById(id); requirePlaying(g);
        if(g.determiningTeamOrder) return rollForTeamOrder(g);
        if(!g.canThrow || g.selectedResult!=null) throw new IllegalStateException("throw is not allowed in the current turn stage");
        String faces=""; for(int i=0;i<4;i++) faces+=nextStickIsBack.getAsBoolean()?"B":"F";
        // Stick 1 is the designated marked stick for this ruleset.
        int marked=1; ThrowResult result=ThrowClassifier.classify(faces,marked,g.backDoEnabled);
        ThrowView view=new ThrowView(result,faces+" (marked="+marked+")"); g.pendingResults.add(view);
        g.canThrow=result==ThrowResult.YUT||result==ThrowResult.MO;
        g.extraThrowReason=g.canThrow?"YUT_MO":null;
        g.version++; games.save(g);
        return new RollResponse(g,view,g.canThrow);
    }
    private RollResponse rollForTeamOrder(GameState g) {
        g.canThrow=false;
        g.extraThrowReason=null;
        List<Integer> group=g.teamOrderGroups.get(0);
        int teamIndex=group.get(g.teamOrderCursor);
        String faces=""; for(int i=0;i<4;i++) faces+=nextStickIsBack.getAsBoolean()?"B":"F";
        int marked=1;
        ThrowResult result=ThrowClassifier.classify(faces,marked,g.backDoEnabled);
        Team team=g.teams.get(teamIndex);
        g.teamOrderRoundResultsByInputIndex.set(team.inputIndex,result);
        g.teamOrderThrows.add(new TeamOrderThrow(team.id,team.name,team.inputIndex,team.inputIndex,result,faces+" (marked="+marked+")"));
        g.version++;
        g.teamOrderCursor++;
        if(g.teamOrderCursor<group.size()) {
            setTeamOrderActor(g,group.get(g.teamOrderCursor));
        } else {
            List<List<Integer>> partitions=new ArrayList<>();
            group.stream().sorted(Comparator.comparingInt((Integer index)->teamOrderRank(g.teamOrderRoundResultsByInputIndex.get(index))).reversed())
                    .forEach(index->{
                        ThrowResult score=g.teamOrderRoundResultsByInputIndex.get(index);
                        if(partitions.isEmpty() || teamOrderRank(g.teamOrderRoundResultsByInputIndex.get(partitions.get(partitions.size()-1).get(0)))!=teamOrderRank(score))
                            partitions.add(new ArrayList<>());
                        partitions.get(partitions.size()-1).add(index);
                    });
            g.teamOrderGroups.remove(0);
            g.teamOrderGroups.addAll(0,partitions);
            while(!g.teamOrderGroups.isEmpty() && g.teamOrderGroups.get(0).size()==1) {
                g.determinedTeamOrder.add(g.teamOrderGroups.remove(0).get(0));
            }
            if(g.teamOrderGroups.isEmpty()) {
                List<Team> ordered=g.determinedTeamOrder.stream().map(g.teams::get).toList();
                g.teams=new ArrayList<>(ordered);
                g.activeTeam=0; g.activeParticipant=g.teams.get(0).participants.get(0);
                g.determiningTeamOrder=false; g.teamOrderCursor=0; g.canThrow=true; g.turnNo=1;
            } else {
                g.teamOrderCursor=0;
                setTeamOrderActor(g,g.teamOrderGroups.get(0).get(0));
            }
        }
        games.save(g);
        ThrowView view=new ThrowView(result,faces+" (marked="+marked+")");
        return new RollResponse(g,view,false);
    }
    private int teamOrderRank(ThrowResult result) {
        return switch(result) { case MO->5; case YUT->4; case GEOL->3; case GAE->2; case DO,BACK_DO->1; };
    }
    private void setTeamOrderActor(GameState g,int teamIndex) {
        g.activeTeam=teamIndex; g.activeParticipant=g.teams.get(teamIndex).participants.get(0);
    }
    public synchronized GameState select(String id,String value) {
        GameState g=games.findById(id); requirePlaying(g);
        if(g.determiningTeamOrder) throw new IllegalStateException("result selection is not allowed during team order");
        if(g.canThrow) throw new IllegalStateException("finish bonus throws before selecting a result");
        if(g.selectedResult!=null) throw new IllegalStateException("a result is already selected for movement");
        if(g.pendingResults.isEmpty()) throw new IllegalStateException("throw before selecting a result");
        ThrowResult result=parse(value);
        if(g.pendingResults.stream().noneMatch(r->r.result()==result)) throw new IllegalArgumentException("result is not pending");
        g.selectedResult=result; g.version++; return games.save(g);
    }
    public synchronized List<Map<String,Object>> moves(String id,String value) {
        GameState g=games.findById(id); requirePlaying(g);
        if(g.determiningTeamOrder) throw new IllegalStateException("moves are not available during team order");
        if(g.selectedResult==null) throw new IllegalStateException("select a pending result before requesting moves");
        ThrowResult result=parse(value);
        if(g.selectedResult!=result) throw new IllegalArgumentException("move result does not match selected result");
        return movesForResult(g,result);
    }
    private List<Map<String,Object>> movesForTeamResult(GameState game,int teamIndex,ThrowResult result) {
        GameState analysis=copyForAnalysis(game);
        analysis.activeTeam=teamIndex;
        return movesForResult(analysis,result);
    }
    private List<Map<String,Object>> movesForResult(GameState g,ThrowResult result) {
        Team team=g.teams.get(g.activeTeam);
        List<Map<String,Object>> moves=new ArrayList<>();
        boolean hasBoardPiece=team.pieces.stream().anyMatch(p->p.position>=0&&!p.finished);
        if(result==ThrowResult.BACK_DO&&!hasBoardPiece&&g.noPiecesPolicy==BoardEngine.NoPiecesPolicy.SPEND_ONLY)
            return List.of(Map.of("pieceId","SPEND_BACK_DO","from",-1,"destination",0,"finishes",false,"captureCount",0));
        Map<Integer,List<Piece>> candidatesByPosition=new LinkedHashMap<>();
        for(Piece piece:team.pieces) if(!piece.finished) {
            if(piece.position<0) {
                candidatesByPosition.put(-candidatesByPosition.size()-1,List.of(piece));
            } else candidatesByPosition.computeIfAbsent(piece.position,ignored->new ArrayList<>()).add(piece);
        }
        for(List<Piece> group:candidatesByPosition.values()) {
            Piece p=group.get(0); int from=p.position, to; boolean finished=false;
            if(result==ThrowResult.BACK_DO) {
                if(from<0) { if(hasBoardPiece) continue; if(g.noPiecesPolicy==BoardEngine.NoPiecesPolicy.SPEND_ONLY) continue; to=g.noPiecesPolicy==BoardEngine.NoPiecesPolicy.PLACE_FIRST?1:19; }
                else to=BoardEngine.reverseDestinations(from,p.trail,new BoardEngine.BackDoRules(g.noPiecesPolicy,g.startBackDoPolicy),false).get(0);
            } else if(from<0) to=result.steps();
            else {BoardEngine.Step step=BoardEngine.move(from,result);to=step.position();finished=step.finished();}
            List<Integer> destinations=result==ThrowResult.BACK_DO&&from>=0
                    ? BoardEngine.reverseDestinations(from,p.trail,new BoardEngine.BackDoRules(g.noPiecesPolicy,g.startBackDoPolicy),false)
                    : List.of(to);
            if(result==ThrowResult.BACK_DO && from>=0 && group.size()>1) {
                LinkedHashSet<Integer> groupDestinations=new LinkedHashSet<>();
                for(Piece member:group) groupDestinations.addAll(BoardEngine.reverseDestinations(from,member.trail,
                        new BoardEngine.BackDoRules(g.noPiecesPolicy,g.startBackDoPolicy),false));
                destinations=List.copyOf(groupDestinations); to=destinations.get(0);
            }
            Map<Integer,Integer> captureCountsByDestination=new LinkedHashMap<>();
            for(int destination:destinations) captureCountsByDestination.put(destination,
                    finished?0:countCapturableOpponents(g,g.activeTeam,destination));
            Map<String,Object> candidate=new LinkedHashMap<>();
            candidate.put("pieceId",p.id); candidate.put("pieceIds",group.stream().map(member->member.id).toList());
            candidate.put("pieceCount",group.size()); candidate.put("from",from); candidate.put("destination",to);
            candidate.put("destinations",destinations); candidate.put("finishes",finished);
            candidate.put("captureCountsByDestination",Collections.unmodifiableMap(captureCountsByDestination));
            if(destinations.size()==1) candidate.put("captureCount",captureCountsByDestination.get(destinations.get(0)));
            moves.add(Collections.unmodifiableMap(candidate));
        }
        if(moves.isEmpty()) throw new IllegalStateException("no legal moves are available");
        return moves;
    }
    private int countCapturableOpponents(GameState game,int activeTeam,int destination) {
        if(destination<0) return 0;
        int count=0;
        for(int teamIndex=0;teamIndex<game.teams.size();teamIndex++) if(teamIndex!=activeTeam)
            for(Piece piece:game.teams.get(teamIndex).pieces)
                if(!piece.finished&&piece.position==destination) count++;
        return count;
    }
    private void removePendingResult(GameState game,ThrowResult result) {
        for(int i=0;i<game.pendingResults.size();i++) if(game.pendingResults.get(i).result()==result) {
            game.pendingResults.remove(i);
            break;
        }
    }
    public synchronized GameState move(String id,MoveRequest request) {
        GameState g=games.findById(id); requirePlaying(g);
        if(g.determiningTeamOrder) throw new IllegalStateException("moves are not allowed during team order");
        if(g.selectedResult==null) throw new IllegalStateException("select a result first");
        boolean hasBoardPiece=g.teams.get(g.activeTeam).pieces.stream().anyMatch(p->p.position>=0&&!p.finished);
        if(g.selectedResult==ThrowResult.BACK_DO && !hasBoardPiece && g.noPiecesPolicy==BoardEngine.NoPiecesPolicy.SPEND_ONLY) {
            if(!request.pieceId().equals("SPEND_BACK_DO") || request.destination()!=0)
                throw new IllegalArgumentException("invalid back-do spend action");
            consume(g); g.extraThrowReason=null; if(!g.pendingResults.isEmpty()) g.canThrow=false; else advance(g); g.version++; return games.save(g);
        }
        Team team=g.teams.get(g.activeTeam); Piece chosen=team.pieces.stream().filter(p->p.id.equals(request.pieceId())).findFirst().orElseThrow(()->new IllegalArgumentException("unknown piece"));
        if(chosen.finished || chosen.position==-2) throw new IllegalArgumentException("finished piece cannot move");
        List<Piece> group=chosen.position>=0 ? team.pieces.stream().filter(p->p.position==chosen.position&&!p.finished).toList() : List.of(chosen);
        int start=chosen.position;
        if(g.selectedResult==ThrowResult.BACK_DO) {
            if(start<0) {
                if(hasBoardPiece) throw new IllegalArgumentException("back-do cannot place a waiting piece while a team piece is on the board");
                int dest=g.noPiecesPolicy==BoardEngine.NoPiecesPolicy.PLACE_FIRST?1:19; if(request.destination()!=dest) throw new IllegalArgumentException("invalid back-do destination");
                chosen.position=dest; chosen.trail.add(dest);
            } else {
                List<Integer> destinations=new ArrayList<>();
                for(Piece member:group) destinations.addAll(BoardEngine.reverseDestinations(start,member.trail,
                        new BoardEngine.BackDoRules(g.noPiecesPolicy,g.startBackDoPolicy),false));
                int dest=request.destination();
                if(!destinations.contains(dest)) throw new IllegalArgumentException("invalid back-do destination; expected one of "+destinations);
                for(Piece p:group) { recordBackward(p,dest); p.position=dest; }
            }
        } else {
            BoardEngine.Step step= start<0 ? null : BoardEngine.move(start,g.selectedResult);
            int dest=start<0?g.selectedResult.steps():step.position();
            boolean finished=start>=0&&step.finished();
            if(request.destination()!=dest) throw new IllegalArgumentException("invalid destination; expected "+dest);
            List<Integer> traversed=start<0?BoardEngine.entryPath(g.selectedResult):BoardEngine.forwardPath(start,g.selectedResult);
            for(Piece p:group) {
                p.trail.addAll(traversed);
                if(finished) {p.finished=true;p.position=-2;} else p.position=dest;
            }
        }
        boolean caught=false;
        int capturedPieces=0;
        ThrowResult usedResult=g.selectedResult;
        int dest=chosen.position;
        if(dest>=0) for(int t=0;t<g.teams.size();t++) if(t!=g.activeTeam) for(Piece p:g.teams.get(t).pieces) if(!p.finished&&p.position==dest) {p.position=-1;p.trail.clear();caught=true;capturedPieces++;}
        if(caught) { team.captureCount++; team.capturedPieces+=capturedPieces; }
        if(group.size()>1) team.stackCount++;
        boolean teamFinished=team.pieces.stream().allMatch(p->p.finished);
        if(teamFinished) { team.rank=g.nextRank++; if(g.teams.stream().filter(x->x.rank==0).count()==1) { Team last=g.teams.stream().filter(x->x.rank==0).findFirst().orElseThrow(); last.rank=g.nextRank++; g.status="FINISHED"; } }
        consume(g);
        boolean captureBonus=caught&&usedResult!=ThrowResult.YUT&&usedResult!=ThrowResult.MO;
        if(g.status.equals("PLAYING")&&(captureBonus||g.canThrow)) {
            g.canThrow=true;
            g.extraThrowReason=captureBonus?"CAPTURE":null;
        }
        else if(g.status.equals("PLAYING")&&!g.pendingResults.isEmpty()) { g.canThrow=false; g.extraThrowReason=null; }
        else if(g.status.equals("PLAYING")) advance(g);
        else g.extraThrowReason=null;
        g.version++; return games.save(g);
    }
    private void consume(GameState g) { ThrowResult result=g.selectedResult; for(int i=0;i<g.pendingResults.size();i++) if(g.pendingResults.get(i).result()==result) {g.pendingResults.remove(i);break;} g.selectedResult=null; }
    private void recordBackward(Piece piece,int destination) {
        int last=piece.trail.isEmpty()?Integer.MIN_VALUE:piece.trail.get(piece.trail.size()-1);
        int previous=piece.trail.size()<2?Integer.MIN_VALUE:piece.trail.get(piece.trail.size()-2);
        if(last==piece.position&&previous==destination) piece.trail.remove(piece.trail.size()-1);
        else piece.trail.add(destination);
    }
    private void advance(GameState g) {
        if(g.status.equals("FINISHED")) return;
        g.extraThrowReason=null;
        Team completed=g.teams.get(g.activeTeam);
        if(completed.rank==0) completed.participantIndex=(completed.participantIndex+1)%completed.participants.size();
        for(int offset=1;offset<=g.teams.size();offset++) {
            int candidate=(g.activeTeam+offset)%g.teams.size();
            Team next=g.teams.get(candidate);
            if(next.rank==0) {g.activeTeam=candidate;g.activeParticipant=next.participants.get(next.participantIndex);g.canThrow=true;g.turnNo++;return;}
        }
        g.status="FINISHED";
    }
    private ThrowResult parse(String s) {try{return ThrowResult.valueOf(s.toUpperCase());}catch(Exception e){throw new IllegalArgumentException("unknown result");}}
    private void requirePlaying(GameState g) {if(!g.status.equals("PLAYING"))throw new IllegalStateException("game is finished");}
}
