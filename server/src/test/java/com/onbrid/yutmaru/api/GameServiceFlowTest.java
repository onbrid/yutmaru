package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.api.GameModels.*;
import com.onbrid.yutmaru.game.BoardEngine;
import com.onbrid.yutmaru.game.ThrowResult;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

class GameServiceFlowTest {
    private static final String TEST_DEVICE_ID = "00000000-0000-0000-0000-000000000001";
    private final Map<GameService, com.onbrid.yutmaru.storage.InMemoryGameRepository> repositories = new IdentityHashMap<>();

    private GameService newService() {
        var repository = new com.onbrid.yutmaru.storage.InMemoryGameRepository();
        GameService service = new GameService(repository);
        repositories.put(service, repository);
        return service;
    }

    private GameState createGame(GameService service, CreateGameRequest request) {
        GameState created = service.create(request, TEST_DEVICE_ID);
        return repositories.get(service).findById(created.id);
    }
    private record PieceSnapshot(String id,int position,boolean finished,List<Integer> trail) {}
    private record TeamSnapshot(int rank,int participantIndex,int captureCount,int capturedPieces,int stackCount,List<PieceSnapshot> pieces) {}
    private record ThrowSnapshot(ThrowResult result,String faces) {}
    private record TeamOrderSnapshot(String teamId,String teamName,int teamIndex,int inputIndex,ThrowResult result,String faces) {}
    private record GameSnapshot(String status,long version,int turnNo,int activeTeam,String activeParticipant,int nextRank,
            List<ThrowSnapshot> pendingResults,ThrowResult selectedResult,boolean canThrow,List<Integer> ranks,
            boolean determiningTeamOrder,int teamOrderCursor,List<List<Integer>> teamOrderGroups,
            List<Integer> determinedTeamOrder,List<TeamOrderSnapshot> teamOrderThrows,List<TeamSnapshot> teams) {}

    private GameSnapshot snapshot(GameState game) {
        return new GameSnapshot(game.status,game.version,game.turnNo,game.activeTeam,game.activeParticipant,game.nextRank,
            game.pendingResults.stream().map(view->new ThrowSnapshot(view.result(),view.faces())).toList(),game.selectedResult,game.canThrow,
            game.teams.stream().map(team->team.rank).toList(),game.determiningTeamOrder,game.teamOrderCursor,
            game.teamOrderGroups.stream().map(List::copyOf).toList(),List.copyOf(game.determinedTeamOrder),
            game.teamOrderThrows.stream().map(t->new TeamOrderSnapshot(t.teamId(),t.teamName(),t.teamIndex(),t.inputIndex(),t.result(),t.faces())).toList(),
            game.teams.stream().map(team->new TeamSnapshot(team.rank,team.participantIndex,team.captureCount,team.capturedPieces,team.stackCount,team.pieces.stream()
                .map(piece->new PieceSnapshot(piece.id,piece.position,piece.finished,List.copyOf(piece.trail))).toList())).toList());
    }

    private CreateGameRequest request(int pieces, boolean backDo) {
        return new CreateGameRequest(List.of(new TeamInput("Blue",List.of("Min","Jisu")),new TeamInput("Red",List.of("Hong"))),pieces,backDo,
            BoardEngine.NoPiecesPolicy.SPEND_ONLY,BoardEngine.StartBackDoPolicy.LAST_BEFORE_START);
    }
    private CreateGameRequest request(List<TeamInput> teams) {
        return new CreateGameRequest(teams,2,false,BoardEngine.NoPiecesPolicy.SPEND_ONLY,
            BoardEngine.StartBackDoPolicy.LAST_BEFORE_START);
    }
    private TeamInput team(String name,String... participants) { return new TeamInput(name,List.of(participants)); }
    private CreateGameRequest orderRequest(List<TeamInput> teams,boolean enabled,boolean backDo) {
        return new CreateGameRequest(teams,2,backDo,BoardEngine.NoPiecesPolicy.SPEND_ONLY,
                BoardEngine.StartBackDoPolicy.LAST_BEFORE_START,enabled);
    }
    private GameService serviceForFaces(String... faces) {
        ArrayDeque<Boolean> sticks=new ArrayDeque<>();
        for(String face:faces) for(char side:face.toCharArray()) sticks.add(side=='B');
        BooleanSupplier random=()->{ if(sticks.isEmpty()) throw new AssertionError("unexpected random draw"); return sticks.removeFirst(); };
        var repository = new com.onbrid.yutmaru.storage.InMemoryGameRepository();
        GameService service = new GameService(repository,random);
        repositories.put(service, repository);
        return service;
    }
    private void advanceWithFixedDo(GameService service,GameState game) {
        for(Team team:game.teams) if(team.rank==0)
            for(Piece piece:team.pieces) { piece.position=-1; piece.finished=false; piece.trail.clear(); }
        Team active=game.teams.get(game.activeTeam);
        game.pendingResults.clear(); game.pendingResults.add(new ThrowView(ThrowResult.DO,"fixed"));
        game.selectedResult=ThrowResult.DO; game.canThrow=false;
        service.move(game.id,new MoveRequest(active.pieces.get(0).id,ThrowResult.DO.steps()));
    }
    private void hold(GameState game,ThrowResult... results) {
        for(ThrowResult r:results) game.pendingResults.add(new ThrowView(r,"fixed"));
        game.canThrow=false;
    }

    @Test void createsGamesWithTwoThreeAndFourTeamsAndSequentialPieceIds() {
        for(int count=2;count<=4;count++) {
            List<TeamInput> teams=new java.util.ArrayList<>();
            for(int i=0;i<count;i++) teams.add(team("Team"+i,"P"+i));
            GameState game=createGame(newService(), request(teams));
            assertEquals(count,game.teams.size());
            for(int i=0;i<count;i++) {
                assertEquals("Team"+i,game.teams.get(i).name);
                assertEquals("T"+(i+1),game.teams.get(i).id);
                assertEquals(i,game.teams.get(i).inputIndex);
                assertEquals(List.of("T"+(i+1)+"-P1","T"+(i+1)+"-P2"),game.teams.get(i).pieces.stream().map(p->p.id).toList());
            }
        }
    }

    @Test void teamOrderIsOptInAndDefaultCreationStillStartsImmediately() {
        List<TeamInput> teams=List.of(team("A","A0"),team("B","B0"));
        for(Boolean enabled:new Boolean[]{null,false}) {
            GameState game=createGame(newService(), orderRequest(teams,Boolean.TRUE.equals(enabled),false));
            assertEquals("THROW",game.getTurnStage()); assertFalse(game.determiningTeamOrder);
            assertEquals(1,game.turnNo);
            assertEquals("A",game.teams.get(0).name);
        }
        GameState order=createGame(newService(), orderRequest(teams,true,false));
        assertEquals("TEAM_ORDER",order.getTurnStage()); assertTrue(order.determiningTeamOrder); assertEquals(0,order.turnNo);
    }

    @Test void teamOrderRanksTwoToFourTeamsByRuleScore() {
        String[] scores={"BFFF","FFFF","BBBF","BBBB"}; // DO, MO, GEOL, YUT
        for(int count=2;count<=4;count++) {
            List<TeamInput> inputs=new java.util.ArrayList<>();
            for(int i=0;i<count;i++) inputs.add(team("T"+i,"P"+i));
            GameService service=serviceForFaces(Arrays.copyOf(scores,count));
            GameState game=createGame(service, orderRequest(inputs,true,false));
            for(int i=0;i<count;i++) {
                assertEquals("TEAM_ORDER",game.getTurnStage());
                assertEquals(i,game.activeTeam);
                long before=game.version;
                RollResponse roll=service.roll(game.id);
                assertEquals(before+1,game.version,"each order toss increments version once");
                assertEquals(game.version,service.get(game.id, TEST_DEVICE_ID).version,"each order toss is stored");
                TeamOrderThrow saved=service.get(game.id, TEST_DEVICE_ID).teamOrderThrows.get(i);
                assertEquals("T"+(i+1),saved.teamId()); assertEquals("T"+i,saved.teamName());
                assertEquals(i,saved.inputIndex()); assertEquals(i,saved.teamIndex());
                assertFalse(roll.extraThrowAvailable());
                if(game.determiningTeamOrder) {
                    assertEquals(0,game.turnNo,"order-toss events stay outside normal play turns");
                    assertFalse(game.canThrow,"YUT/MO in order toss must not grant extra toss");
                } else {
                    assertEquals("THROW",game.getTurnStage());
                    assertTrue(game.canThrow,"resolving the final order toss starts normal play");
                    assertEquals(1,game.turnNo,"normal turn numbering starts when order resolution ends");
                }
                assertTrue(game.pendingResults.isEmpty(),"order results never enter board-play results");
            }
            List<String> expected=count==2?List.of("T1","T0"):
                    count==3?List.of("T1","T2","T0"):List.of("T1","T3","T2","T0");
            assertEquals(expected,game.teams.stream().map(team->team.name).toList());
            for(TeamOrderThrow history:service.get(game.id, TEST_DEVICE_ID).teamOrderThrows) {
                Team byIdentity=game.teams.stream().filter(team->team.id.equals(history.teamId())).findFirst().orElseThrow();
                assertEquals(history.teamName(),byIdentity.name);
                assertEquals(history.inputIndex(),byIdentity.inputIndex);
                assertEquals("T"+(history.inputIndex()+1),history.teamId());
                assertEquals(history.inputIndex(),history.teamIndex());
            }
            assertEquals("THROW",game.getTurnStage()); assertFalse(game.determiningTeamOrder);
            assertEquals(0,game.activeTeam); assertEquals(game.teams.get(0).participants.get(0),game.activeParticipant);
            assertEquals(count,game.teamOrderThrows.size());
        }
    }

    @Test void turnNumberChangesOnlyWhenAPlayTurnAdvances() {
        GameService service=serviceForFaces("BBBB","BFFF"); // YUT then DO bonus toss
        GameState game=createGame(service, request(2,false));
        assertEquals(1,game.turnNo);
        service.roll(game.id);
        assertEquals(1,game.turnNo,"ordinary throw does not advance turn number");
        service.roll(game.id);
        assertEquals(1,game.turnNo,"bonus throw remains in the same turn");

        service.select(game.id,ThrowResult.DO.name());
        assertEquals(1,game.turnNo,"selecting a result remains in the same turn");
        service.move(game.id,new MoveRequest("T1-P1",1));
        assertEquals(1,game.turnNo,"unused results keep the current turn");
        service.select(game.id,ThrowResult.YUT.name());
        assertEquals(1,game.turnNo);
        service.move(game.id,new MoveRequest("T1-P1",5));
        assertEquals(2,game.turnNo,"the next team's turn increments exactly once");
        assertEquals(1,game.activeTeam);
    }

    @Test void capturesAndMovesAStackCountActualEffectsOncePerMove() {
        GameService service=newService();
        GameState game=createGame(service, request(2,false));
        Team active=game.teams.get(0), opponent=game.teams.get(1);
        Piece stackLead=active.pieces.get(0), stacked=active.pieces.get(1);
        stackLead.position=1; stackLead.trail.add(1);
        stacked.position=1; stacked.trail.add(1);
        for(Piece piece:opponent.pieces) { piece.position=2; piece.trail.add(2); }
        hold(game,ThrowResult.DO); game.selectedResult=ThrowResult.DO;

        service.move(game.id,new MoveRequest(stackLead.id,2));

        assertEquals(1,active.captureCount,"one move that captures multiple pieces counts as one capture");
        assertEquals(2,active.capturedPieces,"captured piece statistic counts each opponent reset");
        assertEquals(1,active.stackCount,"moving a stack counts once for the move");
        assertEquals(2,stackLead.position); assertEquals(2,stacked.position);
        assertEquals(List.of(-1,-1),opponent.pieces.stream().map(piece->piece.position).toList());

        assertEquals(0,opponent.captureCount); assertEquals(0,opponent.capturedPieces); assertEquals(0,opponent.stackCount);
        assertEquals(1,active.captureCount,"the single successful move must not count effects twice");
        assertEquals(1,active.stackCount);
    }

    @Test void finishingTheLastTeamDoesNotCreateAnotherTurnNumber() {
        GameService service=newService();
        GameState game=createGame(service, request(List.of(team("A","A0"),team("B","B0"),team("C","C0"))));
        game.teams.get(0).rank=1;
        game.teams.get(1).pieces.get(1).finished=true;
        game.teams.get(1).pieces.get(1).position=-2;
        game.nextRank=2;
        game.activeTeam=1;
        game.activeParticipant="B0";
        game.turnNo=2;
        Piece finishing=game.teams.get(1).pieces.get(0);
        finishing.position=28; finishing.trail.add(28);
        hold(game,ThrowResult.GEOL); game.selectedResult=ThrowResult.GEOL;

        service.move(game.id,new MoveRequest(finishing.id,0));

        assertEquals("FINISHED",game.status);
        assertEquals(2,game.turnNo,"finishing the second of three teams closes the match without starting the last team's turn");
        assertEquals(3,game.teams.get(2).rank,"the only remaining team receives the final rank");
    }

    @Test void onlyTiedDoAndBackDoTeamsRetossAndResolveInDescendingOrder() {
        GameService service=serviceForFaces("FFFF","FBFF","BFFF","BFFF","FFFF");
        GameState game=createGame(service, orderRequest(List.of(team("MO","M"),team("DO","D"),team("BACK","B")),true,true));
        for(int i=0;i<3;i++) {
            long before=game.version; service.roll(game.id);
            assertEquals(before+1,game.version); assertEquals(game.version,service.get(game.id, TEST_DEVICE_ID).version);
            assertEquals(i+1,service.get(game.id, TEST_DEVICE_ID).teamOrderThrows.size());
        } // MO is fixed first; DO and BACK_DO tie.
        assertEquals("TEAM_ORDER",game.getTurnStage()); assertEquals(1,game.activeTeam);
        assertEquals(3,game.teamOrderThrows.size());
        for(int i=3;i<5;i++) {
            long before=game.version; service.roll(game.id);
            assertEquals(before+1,game.version); assertEquals(game.version,service.get(game.id, TEST_DEVICE_ID).version);
            assertEquals(i+1,service.get(game.id, TEST_DEVICE_ID).teamOrderThrows.size());
        }
        assertEquals(List.of("MO","BACK","DO"),game.teams.stream().map(team->team.name).toList());
        assertEquals(List.of(ThrowResult.MO,ThrowResult.DO,ThrowResult.BACK_DO,ThrowResult.BACK_DO,ThrowResult.MO),
                game.teamOrderThrows.stream().map(TeamOrderThrow::result).toList());
        assertEquals("THROW",game.getTurnStage()); assertEquals(5,game.teamOrderThrows.size());
        for(TeamOrderThrow history:service.get(game.id, TEST_DEVICE_ID).teamOrderThrows) {
            Team byIdentity=game.teams.stream().filter(team->team.id.equals(history.teamId())).findFirst().orElseThrow();
            assertEquals(history.teamName(),byIdentity.name);
            assertEquals(history.inputIndex(),byIdentity.inputIndex);
            assertEquals(history.inputIndex(),history.teamIndex());
        }
    }

    @Test void rejectsBoardCommandsDuringTeamOrderWithoutChangingStoredSnapshot() {
        GameService service=serviceForFaces("FFFF","BFFF");
        GameState game=createGame(service, orderRequest(List.of(team("A","A0"),team("B","B0")),true,false));
        service.roll(game.id);
        GameSnapshot before=snapshot(service.get(game.id, TEST_DEVICE_ID));
        assertThrows(IllegalStateException.class,()->service.select(game.id,ThrowResult.DO.name()));
        assertThrows(IllegalStateException.class,()->service.moves(game.id,ThrowResult.DO.name()));
        assertThrows(IllegalStateException.class,()->service.move(game.id,new MoveRequest("T1-P1",1)));
        assertEquals(before,snapshot(service.get(game.id, TEST_DEVICE_ID)));
    }

    @Test void reportsCommandStageAndRejectsOutOfStageCommandsWithoutMutation() {
        GameService service=serviceForFaces("BFFF"); GameState game=createGame(service, request(2,false));
        assertEquals("THROW",game.getTurnStage());
        long initialVersion=game.version;
        assertThrows(IllegalStateException.class,()->service.select(game.id,ThrowResult.DO.name()));
        assertThrows(IllegalStateException.class,()->service.moves(game.id,ThrowResult.DO.name()));
        assertThrows(IllegalStateException.class,()->service.move(game.id,new MoveRequest("T1-P1",1)));
        assertEquals(initialVersion,game.version); assertTrue(game.pendingResults.isEmpty());
        assertNull(game.selectedResult); assertEquals(0,game.activeTeam); assertEquals("THROW",game.getTurnStage());

        service.roll(game.id);
        assertEquals(game.canThrow?"EXTRA_THROW":"SELECT_RESULT",game.getTurnStage());
        ThrowResult pending=game.pendingResults.get(0).result();
        ThrowResult absent=Arrays.stream(ThrowResult.values()).filter(result->game.pendingResults.stream().noneMatch(view->view.result()==result)).findFirst().orElseThrow();
        long rolledVersion=game.version;
        assertThrows(IllegalArgumentException.class,()->service.select(game.id,absent.name()));
        assertThrows(IllegalStateException.class,()->service.move(game.id,new MoveRequest("T1-P1",1)));
        assertEquals(rolledVersion,game.version); assertEquals(List.of(pending),game.pendingResults.stream().map(ThrowView::result).toList());
        assertNull(game.selectedResult); assertEquals(game.canThrow?"EXTRA_THROW":"SELECT_RESULT",game.getTurnStage());

        long beforeSelect=game.version;
        service.select(game.id,pending.name());
        assertEquals(beforeSelect+1,game.version,"successful result selection is a state change and increments version once");
        assertEquals("MOVE",game.getTurnStage());
        long selectedVersion=game.version;
        assertThrows(IllegalStateException.class,()->service.select(game.id,pending.name()));
        assertThrows(IllegalStateException.class,()->service.roll(game.id));
        assertThrows(IllegalArgumentException.class,()->service.moves(game.id,absent.name()));
        assertEquals(selectedVersion,game.version); assertEquals("MOVE",game.getTurnStage()); assertEquals(pending,game.selectedResult);
    }

    @Test void yutYutGaeChainMustFinishBeforeChoosingAndEachMoveConsumesOneResult() {
        GameService service=serviceForFaces("BBBB","BBBB","BBFF"); // YUT, YUT, GAE
        GameState game=createGame(service, request(2,false));
        service.roll(game.id);
        assertEquals("EXTRA_THROW",game.getTurnStage());
        assertThrows(IllegalStateException.class,()->service.select(game.id,ThrowResult.YUT.name()));
        service.roll(game.id);
        assertEquals(List.of(ThrowResult.YUT,ThrowResult.YUT),game.pendingResults.stream().map(ThrowView::result).toList());
        assertEquals("EXTRA_THROW",game.getTurnStage());
        assertThrows(IllegalStateException.class,()->service.select(game.id,ThrowResult.YUT.name()));
        service.roll(game.id);
        assertEquals(List.of(ThrowResult.YUT,ThrowResult.YUT,ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
        assertEquals("SELECT_RESULT",game.getTurnStage());

        service.select(game.id,ThrowResult.YUT.name());
        assertThrows(IllegalStateException.class,()->service.roll(game.id));
        service.move(game.id,new MoveRequest("T1-P1",4));
        assertEquals(List.of(ThrowResult.YUT,ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
        assertNull(game.selectedResult);
        service.select(game.id,ThrowResult.YUT.name());
        List<Map<String,Object>> secondMoves=service.moves(game.id,ThrowResult.YUT.name());
        service.move(game.id,new MoveRequest((String)secondMoves.get(0).get("pieceId"),(Integer)secondMoves.get(0).get("destination")));
        assertEquals(List.of(ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
        service.select(game.id,ThrowResult.GAE.name());
        List<Map<String,Object>> finalMoves=service.moves(game.id,ThrowResult.GAE.name());
        service.move(game.id,new MoveRequest((String)finalMoves.get(0).get("pieceId"),(Integer)finalMoves.get(0).get("destination")));
        assertTrue(game.pendingResults.isEmpty());
        assertEquals(1,game.activeTeam);
        assertEquals("THROW",game.getTurnStage());
    }

    @Test void normalResultCaptureGetsBonusThrowBeforeSelectingUnusedResultButYutCaptureDoesNot() {
        GameService service=serviceForFaces("BFFF","BFFF"); // DO capture, then DO bonus toss
        GameState game=createGame(service, request(2,false));
        game.teams.get(1).pieces.get(0).position=1;
        game.teams.get(1).pieces.get(0).trail.add(1);
        hold(game,ThrowResult.DO,ThrowResult.GEOL); game.selectedResult=ThrowResult.DO;
        service.move(game.id,new MoveRequest("T1-P1",1));
        assertTrue(game.canThrow); assertEquals("EXTRA_THROW",game.getTurnStage());
        assertThrows(IllegalStateException.class,()->service.select(game.id,ThrowResult.GEOL.name()));
        service.roll(game.id);
        assertEquals("SELECT_RESULT",game.getTurnStage());
        assertEquals(List.of(ThrowResult.GEOL,ThrowResult.DO),game.pendingResults.stream().map(ThrowView::result).toList());

        GameService yutService=newService();
        GameState yutCapture=createGame(yutService, request(2,false));
        yutCapture.teams.get(1).pieces.get(0).position=4;
        yutCapture.teams.get(1).pieces.get(0).trail.add(4);
        hold(yutCapture,ThrowResult.YUT,ThrowResult.GEOL); yutCapture.selectedResult=ThrowResult.YUT;
        yutService.move(yutCapture.id,new MoveRequest("T1-P1",4));
        assertFalse(yutCapture.canThrow,"YUT already granted its extra toss before selection");
        assertEquals("SELECT_RESULT",yutCapture.getTurnStage());
        assertEquals(List.of(ThrowResult.GEOL),yutCapture.pendingResults.stream().map(ThrowView::result).toList());
    }

    @Test void teamRotationAndParticipantCursorsStayIndependentForTwoThreeAndFourTeams() {
        for(int count=2;count<=4;count++) {
            List<TeamInput> inputs=List.of(team("A","A0","A1"),team("B","B0"),team("C","C0","C1","C2"),team("D","D0","D1"))
                .subList(0,count);
            GameService service=newService(); GameState game=createGame(service, request(inputs));
            int[] expectedIndexes=new int[count];
            assertEquals(0,game.activeTeam); assertEquals(inputs.get(0).participants().get(0),game.activeParticipant);

            for(int turn=0;turn<count*5;turn++) {
                int outgoing=game.activeTeam;
                advanceWithFixedDo(service,game);
                expectedIndexes[outgoing]=(expectedIndexes[outgoing]+1)%inputs.get(outgoing).participants().size();
                int expectedTeam=(outgoing+1)%count;
                assertEquals(expectedTeam,game.activeTeam,"team after turn "+turn+" in "+count+"-team game");
                assertEquals(inputs.get(expectedTeam).participants().get(expectedIndexes[expectedTeam]),game.activeParticipant,
                    "participant for team "+expectedTeam+" after turn "+turn);
                for(int teamIndex=0;teamIndex<count;teamIndex++)
                    assertEquals(expectedIndexes[teamIndex],game.teams.get(teamIndex).participantIndex);
            }
        }
    }

    @Test void rotationSkipsCompletedTeamsWithoutAdvancingTheirParticipantCursor() {
        GameService service=newService();
        GameState game=createGame(service, request(List.of(team("A","A0","A1"),team("B","B0","B1"),team("C","C0","C1"),team("D","D0","D1"))));
        game.teams.get(1).rank=1;
        advanceWithFixedDo(service,game);
        assertEquals(2,game.activeTeam);
        assertEquals(2,game.turnNo,"skipping a completed team still starts exactly one next team turn");
        assertEquals("C0",game.activeParticipant);
        assertEquals(1,game.teams.get(0).participantIndex);
        assertEquals(0,game.teams.get(1).participantIndex);

        game.teams.get(3).rank=2;
        advanceWithFixedDo(service,game);
        assertEquals(0,game.activeTeam);
        assertEquals(3,game.turnNo,"a second skipped team does not add extra turn increments");
        assertEquals("A1",game.activeParticipant);
        assertEquals(0,game.teams.get(1).participantIndex);
        assertEquals(0,game.teams.get(3).participantIndex);
    }

    @Test void waitingPieceLeavesAndUnusedResultStaysInSameTurn() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        hold(game,ThrowResult.DO,ThrowResult.GAE); game.selectedResult=ThrowResult.DO;
        service.move(game.id,new MoveRequest("T1-P1",1));
        assertEquals(1,game.teams.get(0).pieces.get(0).position);
        assertEquals(List.of(ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
        assertEquals(0,game.activeTeam); assertEquals("Min",game.activeParticipant); assertFalse(game.canThrow);
    }

    @Test void sameSquarePiecesAreOneMoveChoiceAndMoveTogetherWithOneResultConsumed() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        Team active=game.teams.get(0); Piece first=active.pieces.get(0), second=active.pieces.get(1);
        first.position=5; first.trail.addAll(List.of(1,2,3,4,5));
        second.position=5; second.trail.addAll(List.of(1,2,3,4,5));
        hold(game,ThrowResult.DO,ThrowResult.GAE); game.selectedResult=ThrowResult.DO;

        List<Map<String,Object>> choices=service.moves(game.id,ThrowResult.DO.name());
        List<Map<String,Object>> grouped=choices.stream().filter(choice->(int)choice.get("from")==5).toList();
        assertEquals(1,grouped.size());
        assertEquals(List.of(first.id,second.id),grouped.get(0).get("pieceIds"));
        assertEquals(2,grouped.get(0).get("pieceCount"));
        service.move(game.id,new MoveRequest(first.id,20));

        for(Piece member:List.of(first,second)) {
            assertEquals(20,member.position);
            assertEquals(List.of(1,2,3,4,5,20),member.trail);
        }
        assertEquals(List.of(ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
        assertEquals("SELECT_RESULT",game.getTurnStage());
        assertEquals(0,game.activeTeam);
    }

    @Test void bundleCapturesEveryPieceAtDestinationAcrossTwoToFourTeamGame() {
        for(int teamCount=2;teamCount<=4;teamCount++) {
            List<TeamInput> inputs=new java.util.ArrayList<>();
            for(int i=0;i<teamCount;i++) inputs.add(team("Team"+i,"P"+i));
            GameService service=newService(); GameState game=createGame(service, request(inputs));
            Team active=game.teams.get(0); Piece first=active.pieces.get(0), second=active.pieces.get(1);
            first.position=5; first.trail.addAll(List.of(1,2,3,4,5));
            second.position=5; second.trail.addAll(List.of(1,2,3,4,5));
            for(int t=1;t<teamCount;t++) for(Piece opponent:game.teams.get(t).pieces) {
                opponent.position=20; opponent.trail.add(20);
            }
            hold(game,ThrowResult.DO,ThrowResult.GAE); game.selectedResult=ThrowResult.DO;
            service.move(game.id,new MoveRequest(first.id,20));

            for(Piece member:List.of(first,second)) assertEquals(20,member.position);
            for(int t=1;t<teamCount;t++) for(Piece opponent:game.teams.get(t).pieces) {
                assertEquals(-1,opponent.position); assertTrue(opponent.trail.isEmpty());
            }
            assertTrue(game.canThrow); assertEquals("EXTRA_THROW",game.getTurnStage());
            assertEquals(List.of(ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
            assertEquals(0,game.activeTeam);
        }
    }

    @Test void moveCandidatesPreviewExactCapturesWithoutChangingStoredGameIncludingBackDoAtZero() {
        List<TeamInput> inputs=List.of(team("Blue","B"),team("Red","R"),team("Green","G"));
        GameService service=newService(); GameState forward=createGame(service, request(inputs));
        Piece mover=forward.teams.get(0).pieces.get(0); mover.position=4; mover.trail.addAll(List.of(1,2,3,4));
        forward.teams.get(0).pieces.get(1).position=5; // Same-team piece at the destination is not capturable.
        List<Piece> opponents=forward.teams.subList(1,3).stream().flatMap(team->team.pieces.stream()).toList();
        opponents.get(0).position=5; opponents.get(1).position=5; opponents.get(2).position=5;
        opponents.get(3).position=5; opponents.get(3).finished=true;
        hold(forward,ThrowResult.DO); forward.selectedResult=ThrowResult.DO;

        GameSnapshot forwardBefore=snapshot(service.get(forward.id, TEST_DEVICE_ID));
        Map<String,Object> forwardCandidate=service.moves(forward.id,ThrowResult.DO.name()).stream()
                .filter(candidate->candidate.get("pieceId").equals(mover.id)).findFirst().orElseThrow();
        assertEquals(3,forwardCandidate.get("captureCount"));
        assertEquals(forwardBefore,snapshot(service.get(forward.id, TEST_DEVICE_ID)),"candidate lookup must not mutate stored game state");
        service.move(forward.id,new MoveRequest(mover.id,5));
        assertEquals(3,opponents.stream().filter(piece->piece.position==-1).count(),
                "preview count must equal the pieces move() actually captures");
        assertEquals(5,forward.teams.get(0).pieces.get(1).position);
        assertTrue(opponents.get(3).finished);

        GameState reverse=createGame(service, request(2,true));
        Piece backDoMover=reverse.teams.get(0).pieces.get(0);
        backDoMover.position=1; backDoMover.trail.addAll(List.of(0,1));
        Piece atZero=reverse.teams.get(1).pieces.get(0); atZero.position=0;
        Piece finishedAtZero=reverse.teams.get(1).pieces.get(1); finishedAtZero.position=0; finishedAtZero.finished=true;
        hold(reverse,ThrowResult.BACK_DO); reverse.selectedResult=ThrowResult.BACK_DO;
        GameSnapshot reverseBefore=snapshot(service.get(reverse.id, TEST_DEVICE_ID));
        Map<String,Object> reverseCandidate=service.moves(reverse.id,ThrowResult.BACK_DO.name()).stream()
                .filter(candidate->candidate.get("pieceId").equals(backDoMover.id)).findFirst().orElseThrow();
        assertEquals(0,reverseCandidate.get("destination"));
        assertEquals(1,reverseCandidate.get("captureCount"));
        assertEquals(Map.of(0,1),reverseCandidate.get("captureCountsByDestination"));
        assertEquals(reverseBefore,snapshot(service.get(reverse.id, TEST_DEVICE_ID)),"back-do candidate lookup must not mutate stored game state");
        service.move(reverse.id,new MoveRequest(backDoMover.id,0));
        assertEquals(-1,atZero.position,"back-do to zero captures the unfinished opponent at zero");
        assertTrue(finishedAtZero.finished,"finished opponents are not captured again");
    }

    @Test void bundledBackDoPreviewCountsEachDestinationWithoutMutatingState() {
        List<TeamInput> inputs=List.of(team("Blue","B"),team("Red","R"),team("Green","G"));
        GameService service=newService(); GameState game=createGame(service, request(inputs));
        Piece outer=game.teams.get(0).pieces.get(0), diagonal=game.teams.get(0).pieces.get(1);
        outer.position=22; outer.trail.addAll(List.of(19,20,21,22));
        diagonal.position=22; diagonal.trail.addAll(List.of(24,25,26,22));
        Piece at21=game.teams.get(1).pieces.get(0); at21.position=21;
        Piece at26a=game.teams.get(1).pieces.get(1); at26a.position=26;
        Piece at26b=game.teams.get(2).pieces.get(0); at26b.position=26;
        Piece finishedAt26=game.teams.get(2).pieces.get(1); finishedAt26.position=26; finishedAt26.finished=true;
        hold(game,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.BACK_DO;

        GameSnapshot before=snapshot(service.get(game.id, TEST_DEVICE_ID));
        long versionBefore=game.version;
        Map<String,Object> candidate=service.moves(game.id,ThrowResult.BACK_DO.name()).stream()
                .filter(move->move.get("pieceId").equals(outer.id)).findFirst().orElseThrow();
        assertEquals(List.of(21,26),candidate.get("destinations"));
        assertEquals(Map.of(21,1,26,2),candidate.get("captureCountsByDestination"));
        assertFalse(candidate.containsKey("captureCount"),"multi-destination candidates must not imply one scalar count");
        assertEquals(before,snapshot(service.get(game.id, TEST_DEVICE_ID)),"preview lookup must not mutate stored game state");
        assertEquals(versionBefore,game.version);

        service.move(game.id,new MoveRequest(diagonal.id,26));
        assertEquals(-1,at26a.position); assertEquals(-1,at26b.position);
        assertEquals(21,at21.position,"pieces at the unchosen destination must not be captured");
        assertTrue(finishedAt26.finished,"finished opponent pieces are excluded from capture");
    }

    @Test void bundleFinishesAllMembersAndAssignsTeamRankOnce() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        Team active=game.teams.get(0); Piece first=active.pieces.get(0), second=active.pieces.get(1);
        first.position=28; first.trail.addAll(List.of(27,28));
        second.position=28; second.trail.addAll(List.of(26,27,28));
        hold(game,ThrowResult.GAE,ThrowResult.DO); game.selectedResult=ThrowResult.GAE;

        service.move(game.id,new MoveRequest(first.id,0));

        for(Piece member:List.of(first,second)) {
            assertTrue(member.finished); assertEquals(-2,member.position);
            assertEquals(0,member.trail.get(member.trail.size()-1));
        }
        assertEquals(1,active.rank); assertEquals(2,game.teams.get(1).rank);
        assertEquals("FINISHED",game.status); assertEquals("FINISHED",game.getTurnStage());
    }

    @Test void invalidBundlePieceOrDestinationLeavesEntireStateUnchanged() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        Piece first=game.teams.get(0).pieces.get(0), second=game.teams.get(0).pieces.get(1);
        first.position=5; first.trail.addAll(List.of(1,2,3,4,5));
        second.position=5; second.trail.addAll(List.of(1,2,3,4,5));
        hold(game,ThrowResult.DO,ThrowResult.GAE); game.selectedResult=ThrowResult.DO;
        GameSnapshot before=snapshot(game);

        assertThrows(IllegalArgumentException.class,()->service.move(game.id,new MoveRequest(first.id,19)));
        assertEquals(before,snapshot(game));
        assertThrows(IllegalArgumentException.class,()->service.move(game.id,new MoveRequest("unknown-piece",20)));
        assertEquals(before,snapshot(game));
    }

    @Test void captureGrantsSameParticipantAnotherThrowAndKeepsOtherResults() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        game.teams.get(1).pieces.get(0).position=1; game.teams.get(1).pieces.get(0).trail.add(1);
        hold(game,ThrowResult.DO,ThrowResult.GAE); game.selectedResult=ThrowResult.DO;
        service.move(game.id,new MoveRequest("T1-P1",1));
        assertEquals(-1,game.teams.get(1).pieces.get(0).position);
        assertEquals(0,game.activeTeam); assertEquals("Min",game.activeParticipant); assertTrue(game.canThrow);
        assertEquals(List.of(ThrowResult.GAE),game.pendingResults.stream().map(ThrowView::result).toList());
    }

    @Test void lastPieceFinishEndsTwoTeamGameAndAssignsFinalRank() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        Team blue=game.teams.get(0); blue.pieces.get(0).finished=true; blue.pieces.get(0).position=-2;
        blue.pieces.get(1).position=28; blue.pieces.get(1).trail.add(28);
        hold(game,ThrowResult.GEOL); game.selectedResult=ThrowResult.GEOL;
        service.move(game.id,new MoveRequest("T1-P2",0));
        assertEquals("FINISHED",game.status); assertEquals(1,blue.rank); assertEquals(2,game.teams.get(1).rank);
    }

    @Test void multiTeamFinishingOrderAndUnfinishedLastTeamReceiveFinalRanks() {
        for(int teamCount=3;teamCount<=4;teamCount++) {
            List<TeamInput> inputs=new java.util.ArrayList<>();
            for(int i=0;i<teamCount;i++) inputs.add(team("Team"+i,"P"+i));
            GameService service=newService(); GameState game=createGame(service, request(inputs));

            for(int finishingIndex=0;finishingIndex<teamCount-1;finishingIndex++) {
                assertEquals("PLAYING",game.status,"game should continue before the final surviving team is resolved");
                assertEquals(finishingIndex,game.activeTeam,"next unfinished team should take its turn");
                Team finishing=game.teams.get(finishingIndex);
                Piece first=finishing.pieces.get(0), last=finishing.pieces.get(1);
                first.finished=true; first.position=-2;
                last.position=28; last.trail.add(28);
                hold(game,ThrowResult.GEOL); game.selectedResult=ThrowResult.GEOL;

                service.move(game.id,new MoveRequest(last.id,0));

                assertEquals(finishingIndex+1,finishing.rank,"rank follows actual finishing order");
                if(finishingIndex<teamCount-2) {
                    assertEquals("PLAYING",game.status);
                    assertEquals(finishingIndex+1,game.activeTeam,"completed team is skipped");
                }
            }

            Team unfinishedLast=game.teams.get(teamCount-1);
            assertEquals("FINISHED",game.status);
            assertEquals(teamCount,unfinishedLast.rank,"sole remaining team receives the last rank");
            assertTrue(unfinishedLast.pieces.stream().noneMatch(piece->piece.finished),
                "last place is assigned without requiring the remaining team's pieces to finish");
            assertEquals(java.util.stream.IntStream.rangeClosed(1,teamCount).boxed().toList(),
                game.teams.stream().map(team->team.rank).sorted().toList());
        }
    }

    @Test void fixedDoMovesFinishTwoTeamGame() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        int movesMade=0;
        while(game.status.equals("PLAYING")&&movesMade<200) {
            game.pendingResults.clear();
            game.pendingResults.add(new ThrowView(ThrowResult.DO,"fixed"));
            game.selectedResult=ThrowResult.DO;
            game.canThrow=false;

            List<Map<String,Object>> candidates=service.moves(game.id,ThrowResult.DO.name());
            Map<String,Object> choice=candidates.stream().filter(move->(int)move.get("from")>=0)
                .findFirst().orElseGet(()->candidates.stream().filter(move->(int)move.get("from")==-1)
                    .findFirst().orElseThrow());
            service.move(game.id,new MoveRequest((String)choice.get("pieceId"),(int)choice.get("destination")));
            movesMade++;
        }

        assertTrue(movesMade<200,"game should finish within 200 moves");
        assertEquals("FINISHED",game.status);
        assertEquals(List.of(1,2),game.teams.stream().map(team->team.rank).sorted().toList());
    }

    @Test void finishedGameRejectsEveryCommandWithoutChangingState() {
        GameService service=newService(); GameState game=createGame(service, request(2,false));
        int movesMade=0;
        while(game.status.equals("PLAYING")&&movesMade<200) {
            game.pendingResults.clear();
            game.pendingResults.add(new ThrowView(ThrowResult.DO,"fixed"));
            game.selectedResult=ThrowResult.DO;
            game.canThrow=false;

            List<Map<String,Object>> candidates=service.moves(game.id,ThrowResult.DO.name());
            Map<String,Object> choice=candidates.stream().filter(move->(int)move.get("from")>=0)
                .findFirst().orElseGet(()->candidates.stream().filter(move->(int)move.get("from")==-1)
                    .findFirst().orElseThrow());
            service.move(game.id,new MoveRequest((String)choice.get("pieceId"),(int)choice.get("destination")));
            movesMade++;
        }

        assertTrue(movesMade<200,"game should finish within 200 moves");
        assertEquals("FINISHED",game.status);
        GameSnapshot finished=snapshot(game);
        assertThrows(IllegalStateException.class,()->service.roll(game.id));
        assertThrows(IllegalStateException.class,()->service.select(game.id,ThrowResult.DO.name()));
        assertThrows(IllegalStateException.class,()->service.moves(game.id,ThrowResult.DO.name()));
        assertThrows(IllegalStateException.class,()->service.move(game.id,new MoveRequest("T1-P1",1)));
        assertEquals(finished,snapshot(game),"rejected commands must preserve the complete finished game state");
    }

    @Test void backDoCandidatesAreExposedPerPieceAndChosenDestinationIsValidated() {
        GameService service=newService(); GameState game=createGame(service, request(2,true));
        Piece outer=game.teams.get(0).pieces.get(0), diagonal=game.teams.get(0).pieces.get(1);
        outer.position=15; outer.trail.addAll(List.of(14,15));
        diagonal.position=15; diagonal.trail.addAll(List.of(24,15));
        hold(game,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.BACK_DO;

        List<Map<String,Object>> candidates=service.moves(game.id,ThrowResult.BACK_DO.name());
        assertEquals(1,candidates.size());
        assertEquals(List.of(14,24),candidates.get(0).get("destinations"));

        service.move(game.id,new MoveRequest(diagonal.id,24));
        assertEquals(24,outer.position); assertEquals(24,diagonal.position);
        assertEquals(List.of(14,15,24),outer.trail);
        assertEquals(List.of(24),diagonal.trail);
    }

    @Test void multiStepForwardKeepsLastAdjacentSquareForLaterBackDo() {
        GameService service=newService(); GameState game=createGame(service, request(2,true));
        Piece piece=game.teams.get(0).pieces.get(0); piece.position=20; piece.trail.addAll(List.of(19,20));
        hold(game,ThrowResult.GAE); game.selectedResult=ThrowResult.GAE;
        service.move(game.id,new MoveRequest(piece.id,22));
        assertEquals(List.of(19,20,21,22),piece.trail);

        game.activeTeam=0; hold(game,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.BACK_DO;
        assertEquals(List.of(21),service.moves(game.id,ThrowResult.BACK_DO.name()).get(0).get("destinations"));
    }

    @Test void backDoAtStartUsesActualOuterOrDiagonalArrivalAndRejectsOtherBranch() {
        GameService service=newService();
        GameState outerGame=createGame(service, request(2,true));
        Piece outer=outerGame.teams.get(0).pieces.get(0);
        outer.position=18; outer.trail.addAll(List.of(17,18));
        hold(outerGame,ThrowResult.DO,ThrowResult.DO,ThrowResult.BACK_DO);
        outerGame.selectedResult=ThrowResult.DO;
        service.move(outerGame.id,new MoveRequest(outer.id,19));
        service.select(outerGame.id,ThrowResult.DO.name());
        service.move(outerGame.id,new MoveRequest(outer.id,0));
        service.select(outerGame.id,ThrowResult.BACK_DO.name());
        assertEquals(0,outer.position);
        assertEquals(List.of(19),service.moves(outerGame.id,ThrowResult.BACK_DO.name()).get(0).get("destinations"));
        List<Integer> outerTrail=List.copyOf(outer.trail); long outerVersion=outerGame.version;
        assertThrows(IllegalArgumentException.class,()->service.move(outerGame.id,new MoveRequest(outer.id,28)));
        assertEquals(0,outer.position); assertEquals(outerTrail,outer.trail); assertEquals(outerVersion,outerGame.version);
        service.move(outerGame.id,new MoveRequest(outer.id,19));
        assertEquals(19,outer.position); assertEquals(List.of(17,18,19),outer.trail);

        GameState diagonalGame=createGame(service, request(2,true));
        Piece diagonal=diagonalGame.teams.get(0).pieces.get(0);
        diagonal.position=27; diagonal.trail.addAll(List.of(25,26,27));
        hold(diagonalGame,ThrowResult.GAE,ThrowResult.BACK_DO); diagonalGame.selectedResult=ThrowResult.GAE;
        service.move(diagonalGame.id,new MoveRequest(diagonal.id,0));
        service.select(diagonalGame.id,ThrowResult.BACK_DO.name());
        assertEquals(0,diagonal.position);
        assertEquals(List.of(28),service.moves(diagonalGame.id,ThrowResult.BACK_DO.name()).get(0).get("destinations"));
        List<Integer> diagonalTrail=List.copyOf(diagonal.trail); long diagonalVersion=diagonalGame.version;
        assertThrows(IllegalArgumentException.class,()->service.move(diagonalGame.id,new MoveRequest(diagonal.id,19)));
        assertEquals(0,diagonal.position); assertEquals(diagonalTrail,diagonal.trail); assertEquals(diagonalVersion,diagonalGame.version);
        service.move(diagonalGame.id,new MoveRequest(diagonal.id,28));
        assertEquals(28,diagonal.position); assertEquals(List.of(25,26,27,28),diagonal.trail);
    }

    @Test void backDoAtCenterUsesActualIncomingBranchAndRejectsOtherBranch() {
        GameService service=newService();
        for(int[] route:new int[][]{{20,21},{25,26}}) {
            GameState game=createGame(service, request(2,true));
            Piece piece=game.teams.get(0).pieces.get(0);
            piece.position=route[0]; piece.trail.addAll(List.of(route[0]-1,route[0]));
            hold(game,ThrowResult.GAE,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.GAE;
            service.move(game.id,new MoveRequest(piece.id,22));
            service.select(game.id,ThrowResult.BACK_DO.name());
            int expected=route[1]; int invalid=expected==21?26:21;
            assertEquals(22,piece.position);
            assertEquals(List.of(expected),service.moves(game.id,ThrowResult.BACK_DO.name()).get(0).get("destinations"));
            List<Integer> trail=List.copyOf(piece.trail); long version=game.version;
            assertThrows(IllegalArgumentException.class,()->service.move(game.id,new MoveRequest(piece.id,invalid)));
            assertEquals(22,piece.position); assertEquals(trail,piece.trail); assertEquals(version,game.version);
            service.move(game.id,new MoveRequest(piece.id,expected));
            assertEquals(expected,piece.position); assertEquals(route[0]==20?List.of(19,20,21):List.of(24,25,26),piece.trail);
        }
    }

    @Test void multipleResultsInOneTurnAccumulateRouteBeforeBackDo() {
        GameService service=newService(); GameState game=createGame(service, request(2,true));
        Piece piece=game.teams.get(0).pieces.get(0); piece.position=20; piece.trail.addAll(List.of(19,20));
        hold(game,ThrowResult.GAE,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.GAE;
        service.move(game.id,new MoveRequest(piece.id,22));
        assertEquals(0,game.activeTeam); assertEquals(List.of(ThrowResult.BACK_DO),game.pendingResults.stream().map(ThrowView::result).toList());
        service.select(game.id,ThrowResult.BACK_DO.name());
        assertEquals(List.of(21),service.moves(game.id,ThrowResult.BACK_DO.name()).get(0).get("destinations"));
        service.move(game.id,new MoveRequest(piece.id,21));
        assertEquals(21,piece.position); assertEquals(List.of(19,20,21),piece.trail);
    }

    @Test void piecesThatMergeFromDifferentRoutesKeepTheirOwnBackDoHistory() {
        GameService service=newService(); GameState game=createGame(service, request(2,true));
        Piece outer=game.teams.get(0).pieces.get(0), diagonal=game.teams.get(0).pieces.get(1);
        outer.position=20; outer.trail.addAll(List.of(19,20));
        diagonal.position=25; diagonal.trail.addAll(List.of(24,25));
        hold(game,ThrowResult.GAE,ThrowResult.GAE,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.GAE;
        service.move(game.id,new MoveRequest(outer.id,22));
        service.select(game.id,ThrowResult.GAE.name());
        service.move(game.id,new MoveRequest(diagonal.id,22));
        service.select(game.id,ThrowResult.BACK_DO.name());

        List<Map<String,Object>> candidates=service.moves(game.id,ThrowResult.BACK_DO.name());
        assertEquals(1,candidates.size());
        assertEquals(List.of(21,26),candidates.get(0).get("destinations"));
        assertEquals(22,outer.position); assertEquals(22,diagonal.position);
        service.move(game.id,new MoveRequest(diagonal.id,26));
        assertEquals(26,outer.position); assertEquals(26,diagonal.position);
        assertEquals(List.of(19,20,21,22,26),outer.trail);
        assertEquals(List.of(24,25,26),diagonal.trail);
    }

    @Test void moveRejectsFinishedPiecesWithoutChangingGameState() {
        GameService service=newService(); GameState game=createGame(service, request(2,true));
        Piece piece=game.teams.get(0).pieces.get(0);
        piece.finished=true; piece.position=-2; piece.trail.addAll(List.of(27,28,0));
        hold(game,ThrowResult.DO); game.selectedResult=ThrowResult.DO;
        List<Integer> trail=List.copyOf(piece.trail); List<ThrowView> pending=List.copyOf(game.pendingResults);
        long version=game.version; int team=game.activeTeam;
        assertThrows(IllegalArgumentException.class,()->service.move(game.id,new MoveRequest(piece.id,1)));
        assertTrue(piece.finished); assertEquals(-2,piece.position); assertEquals(trail,piece.trail);
        assertEquals(pending,game.pendingResults); assertEquals(ThrowResult.DO,game.selectedResult);
        assertEquals(version,game.version); assertEquals(team,game.activeTeam);

        piece.finished=false;
        assertThrows(IllegalArgumentException.class,()->service.move(game.id,new MoveRequest(piece.id,1)));
        assertFalse(piece.finished); assertEquals(-2,piece.position); assertEquals(trail,piece.trail);
        assertEquals(pending,game.pendingResults); assertEquals(ThrowResult.DO,game.selectedResult);
        assertEquals(version,game.version); assertEquals(team,game.activeTeam);
    }

    @Test void spendOnlyBackDoRequiresDedicatedCommandAndTransitionsExactly() {
        GameService service=newService();

        GameState waitingPieceRequest=createGame(service, request(2,true));
        hold(waitingPieceRequest,ThrowResult.BACK_DO,ThrowResult.DO);
        waitingPieceRequest.selectedResult=ThrowResult.BACK_DO;
        long waitingVersion=waitingPieceRequest.version;
        assertThrows(IllegalArgumentException.class,()->service.move(waitingPieceRequest.id,new MoveRequest("T1-P1",28)));
        assertEquals(-1,waitingPieceRequest.teams.get(0).pieces.get(0).position);
        assertEquals(List.of(-1,-1),waitingPieceRequest.teams.get(0).pieces.stream().map(piece->piece.position).toList());
        assertEquals(List.of(ThrowResult.BACK_DO,ThrowResult.DO),waitingPieceRequest.pendingResults.stream().map(ThrowView::result).toList());
        assertEquals(ThrowResult.BACK_DO,waitingPieceRequest.selectedResult);
        assertEquals(waitingVersion,waitingPieceRequest.version);
        assertEquals(0,waitingPieceRequest.activeTeam); assertEquals("Min",waitingPieceRequest.activeParticipant);
        assertFalse(waitingPieceRequest.canThrow); assertEquals("PLAYING",waitingPieceRequest.status);

        GameState invalidSpendDestination=createGame(service, request(2,true));
        hold(invalidSpendDestination,ThrowResult.BACK_DO,ThrowResult.DO);
        invalidSpendDestination.selectedResult=ThrowResult.BACK_DO;
        long invalidVersion=invalidSpendDestination.version;
        assertThrows(IllegalArgumentException.class,()->service.move(invalidSpendDestination.id,new MoveRequest("SPEND_BACK_DO",28)));
        assertEquals(List.of(ThrowResult.BACK_DO,ThrowResult.DO),invalidSpendDestination.pendingResults.stream().map(ThrowView::result).toList());
        assertEquals(List.of(-1,-1),invalidSpendDestination.teams.get(0).pieces.stream().map(piece->piece.position).toList());
        assertEquals(ThrowResult.BACK_DO,invalidSpendDestination.selectedResult);
        assertEquals(invalidVersion,invalidSpendDestination.version);
        assertEquals(0,invalidSpendDestination.activeTeam); assertEquals("Min",invalidSpendDestination.activeParticipant);
        assertFalse(invalidSpendDestination.canThrow); assertEquals("PLAYING",invalidSpendDestination.status);

        GameState pendingResult=createGame(service, request(2,true));
        hold(pendingResult,ThrowResult.BACK_DO,ThrowResult.DO);
        pendingResult.selectedResult=ThrowResult.BACK_DO;
        long pendingVersion=pendingResult.version;
        service.move(pendingResult.id,new MoveRequest("SPEND_BACK_DO",0));
        assertEquals(-1,pendingResult.teams.get(0).pieces.get(0).position);
        assertEquals(List.of(-1,-1),pendingResult.teams.get(0).pieces.stream().map(piece->piece.position).toList());
        assertEquals(List.of(ThrowResult.DO),pendingResult.pendingResults.stream().map(ThrowView::result).toList());
        assertNull(pendingResult.selectedResult); assertEquals(pendingVersion+1,pendingResult.version);
        assertEquals(0,pendingResult.activeTeam); assertEquals("Min",pendingResult.activeParticipant);
        assertFalse(pendingResult.canThrow); assertEquals("PLAYING",pendingResult.status);

        GameState exhaustedResults=createGame(service, request(2,true));
        hold(exhaustedResults,ThrowResult.BACK_DO);
        exhaustedResults.selectedResult=ThrowResult.BACK_DO;
        long exhaustedVersion=exhaustedResults.version;
        service.move(exhaustedResults.id,new MoveRequest("SPEND_BACK_DO",0));
        assertEquals(List.of(-1,-1),exhaustedResults.teams.get(0).pieces.stream().map(piece->piece.position).toList());
        assertTrue(exhaustedResults.pendingResults.isEmpty()); assertNull(exhaustedResults.selectedResult);
        assertEquals(exhaustedVersion+1,exhaustedResults.version);
        assertEquals(1,exhaustedResults.activeTeam); assertEquals("Hong",exhaustedResults.activeParticipant);
        assertTrue(exhaustedResults.canThrow); assertEquals("PLAYING",exhaustedResults.status);
    }

    @Test void reverseAtStartUsesActualForwardEntryOrConfiguredBackDoEntry() {
        GameService service=newService(); GameState game=createGame(service, request(2,true));
        Piece outer=game.teams.get(0).pieces.get(0), diagonal=game.teams.get(0).pieces.get(1);
        outer.position=0; outer.trail.addAll(List.of(18,19,0));
        diagonal.position=0; diagonal.trail.addAll(List.of(27,28,0));
        hold(game,ThrowResult.BACK_DO); game.selectedResult=ThrowResult.BACK_DO;
        List<Map<String,Object>> candidates=service.moves(game.id,ThrowResult.BACK_DO.name());
        assertEquals(1,candidates.size());
        assertEquals(List.of(19,28),candidates.get(0).get("destinations"));

        Piece fromBackDo=game.teams.get(0).pieces.get(0); fromBackDo.position=0; fromBackDo.trail.clear(); fromBackDo.trail.addAll(List.of(1,0));
        diagonal.position=-1;
        assertEquals(List.of(19),service.moves(game.id,ThrowResult.BACK_DO.name()).stream()
                .filter(move->move.get("pieceId").equals(fromBackDo.id)).findFirst().orElseThrow().get("destinations"));
        game.startBackDoPolicy=BoardEngine.StartBackDoPolicy.FIRST_SQUARE;
        assertEquals(List.of(1),service.moves(game.id,ThrowResult.BACK_DO.name()).stream()
                .filter(move->move.get("pieceId").equals(fromBackDo.id)).findFirst().orElseThrow().get("destinations"));
    }
}
