package com.onbrid.yutmaru.api;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.onbrid.yutmaru.YutmaruApplication;
import com.onbrid.yutmaru.api.GameModels.GameState;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import com.onbrid.yutmaru.storage.GameRepository;
import java.util.function.BooleanSupplier;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class GameApiTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String TEST_DEVICE_ID="00000000-0000-0000-0000-000000000001";
    private final HttpClient client=HttpClient.newHttpClient();

    @TestConfiguration(proxyBeanMethods=false)
    static class FixedRandomConfig {
        @Bean @Primary GameService fixedRandomGameService(GameRepository repository) {
            return new GameService(repository,()->false); // FFFF => MO on every deterministic toss.
        }
    }

    @TestConfiguration(proxyBeanMethods=false)
    static class FixedDoConfig {
        @Bean @Primary GameService fixedDoGameService(GameRepository repository) {
            AtomicInteger faceIndex=new AtomicInteger();
            return new GameService(repository,()->faceIndex.getAndIncrement()==0); // BFFF => DO.
        }
    }

    @Test void teamOrderOptionIsExposedOverHttpAndOrderTossHasNoExtraTurn() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class,FixedRandomConfig.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            HttpResponse<String> created=send("POST",base,"""
              {"teams":[{"name":"Blue","participants":["Min"]},{"name":"Red","participants":["Hong"]}],"piecesPerTeam":2,"backDoEnabled":false,"determineTeamOrder":true}
              """);
            assertEquals(200,created.statusCode(),"game creation response: "+created.body()); JsonNode game=JSON.readTree(created.body()); String id=game.get("id").asText();
            assertEquals("TEAM_ORDER",game.get("turnStage").asText());
            assertTrue(game.get("determiningTeamOrder").asBoolean());
            HttpResponse<String> toss=send("POST",base+"/"+id+"/throws","{}");
            assertEquals(200,toss.statusCode()); JsonNode rolled=JSON.readTree(toss.body());
            assertEquals("MO",rolled.get("thrown").get("result").asText());
            assertFalse(rolled.get("extraThrowAvailable").asBoolean());
            assertEquals("TEAM_ORDER",rolled.get("game").get("turnStage").asText());
            assertTrue(rolled.get("game").get("pendingResults").isEmpty());
        }
    }

    @Test void createsGetsRollsListsCandidatesSelectsAndMovesOverHttp() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class,FixedDoConfig.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            HttpResponse<String> created=send("POST",base,"""
              {"teams":[{"name":"Blue","participants":["Min"]},{"name":"Red","participants":["Hong"]}],"piecesPerTeam":2,"backDoEnabled":false,"noPiecesPolicy":"PLACE_FIRST","startBackDoPolicy":"FIRST_SQUARE"}
              """);
            assertEquals(200,created.statusCode(),"game creation response: "+created.body()); JsonNode game=JSON.readTree(created.body()); String id=game.get("id").asText();
            assertFalse(game.get("teams").get(0).get("computerControlled").asBoolean(),
                    "an omitted computerControlled field defaults to a human team");
            assertEquals("Min",game.get("activeParticipant").asText());
            assertEquals("THROW",game.get("turnStage").asText());
            assertEquals(200,send("GET",base+"/"+id,null).statusCode());
            JsonNode thrown=JSON.readTree(send("POST",base+"/"+id+"/throws","{}").body()).get("thrown"); String result=thrown.get("result").asText();
            assertEquals("DO",result);
            assertEquals(200,send("POST",base+"/"+id+"/result","{\"result\":\""+result+"\"}").statusCode());
            JsonNode candidates=JSON.readTree(send("GET",base+"/"+id+"/moves?result="+result,null).body());
            assertTrue(candidates.size()>0); String pieceId=candidates.get(0).get("pieceId").asText(); int destination=candidates.get(0).get("destination").asInt();
            JsonNode moved=JSON.readTree(send("POST",base+"/"+id+"/moves","{\"pieceId\":\""+pieceId+"\",\"destination\":"+destination+"}").body());
            assertEquals(3,moved.get("version").asLong());
        }
    }

    @Test void pairedHeadersReplaySnapshotsAndReportCurrentVersionConflicts() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class,FixedDoConfig.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            String id=createGame(base), url=base+"/"+id;
            assertEquals(400,sendWithHeaders("POST",url+"/throws","{}","key-only",null).statusCode());
            assertEquals(400,sendWithHeaders("POST",url+"/throws","{}","bad-etag","1").statusCode());

            HttpResponse<String> firstThrow=sendWithHeaders("POST",url+"/throws","{}","throw-1","\"v0\"");
            assertEquals(200,firstThrow.statusCode(),firstThrow.body());
            JsonNode throwSnapshot=JSON.readTree(firstThrow.body());
            assertEquals(1,throwSnapshot.get("game").get("version").asLong());
            HttpResponse<String> replay=sendWithHeaders("POST",url+"/throws","{}","throw-1","\"v99\"");
            assertEquals(200,replay.statusCode());
            assertEquals(throwSnapshot,JSON.readTree(replay.body()),"retry must replay the original response snapshot before checking version");
            assertEquals(1,JSON.readTree(send("GET",url,null).body()).get("version").asLong());

            HttpResponse<String> selected=sendWithHeaders("POST",url+"/result","{\"result\":\"DO\"}","select-1","\"v1\"");
            assertEquals(200,selected.statusCode());
            assertEquals(2,JSON.readTree(selected.body()).get("version").asLong(),"select must increment version once");
            HttpResponse<String> reused=sendWithHeaders("POST",url+"/result","{\"result\":\"GEOL\"}","select-1","\"v2\"");
            assertEquals(409,reused.statusCode());
            JsonNode reusedBody=JSON.readTree(reused.body());
            assertEquals(2,reusedBody.get("currentVersion").asLong());
            assertEquals(2,reusedBody.get("game").get("version").asLong());

            HttpResponse<String> stale=sendWithHeaders("POST",url+"/moves","{\"pieceId\":\"T1-P1\",\"destination\":1}","move-stale","\"v1\"");
            assertEquals(409,stale.statusCode());
            JsonNode staleBody=JSON.readTree(stale.body());
            assertEquals(2,staleBody.get("currentVersion").asLong());
            assertEquals(JSON.readTree(send("GET",url,null).body()),staleBody.get("game"));

            JsonNode candidates=JSON.readTree(send("GET",url+"/moves?result=DO",null).body());
            assertTrue(candidates.size()>0,"selected result should expose at least one legal move");
            JsonNode candidate=candidates.get(0);
            String moveBody=JSON.writeValueAsString(java.util.Map.of(
                    "pieceId",candidate.get("pieceId").asText(),
                    "destination",candidate.get("destination").asInt()));
            HttpResponse<String> moved=sendWithHeaders("POST",url+"/moves",moveBody,"move-1","\"v2\"");
            assertEquals(200,moved.statusCode());
            JsonNode moveSnapshot=JSON.readTree(moved.body());
            assertEquals(3,moveSnapshot.get("version").asLong(),"a successful move increments version exactly once");
            JsonNode afterMove=JSON.readTree(send("GET",url,null).body());

            HttpResponse<String> moveReplay=sendWithHeaders("POST",url+"/moves",moveBody,"move-1","\"v99\"");
            assertEquals(200,moveReplay.statusCode());
            assertEquals(moveSnapshot,JSON.readTree(moveReplay.body()),"same key and body must replay the original move response");
            JsonNode afterReplay=JSON.readTree(send("GET",url,null).body());
            assertEquals(3,afterReplay.get("version").asLong(),"replaying a move must not increment version again");
            assertEquals(afterMove,afterReplay,"replaying a move must not change game state or piece positions again");
        }
    }

    @Test void commandHeadersRejectOverlongKeysWithoutMutation() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            String id=createGame(base), url=base+"/"+id+"/throws";
            assertEquals(400,sendWithHeaders("POST",url,"{}","x".repeat(81),"\"v0\"").statusCode());
            assertEquals(0,JSON.readTree(send("GET",base+"/"+id,null).body()).get("version").asLong());
        }
    }

    @Test void createAcceptsThreeTeamsAndRejectsTeamCountsOutsideTwoToFour() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            String threeTeams="""
              {"teams":[{"name":"A","participants":["A0"]},{"name":"B","participants":["B0","B1"]},{"name":"C","participants":["C0"]}],"piecesPerTeam":2,"backDoEnabled":false,"noPiecesPolicy":"PLACE_FIRST","startBackDoPolicy":"FIRST_SQUARE"}
              """;
            assertEquals(200,send("POST",base,threeTeams).statusCode());
            assertEquals(400,send("POST",base,"""
              {"teams":[{"name":"A","participants":["A0"]}],"piecesPerTeam":2,"backDoEnabled":false}
              """).statusCode());
            assertEquals(400,send("POST",base,"""
              {"teams":[{"name":"A","participants":["A0"]},{"name":"B","participants":["B0"]},{"name":"C","participants":["C0"]},{"name":"D","participants":["D0"]},{"name":"E","participants":["E0"]}],"piecesPerTeam":2,"backDoEnabled":false}
              """).statusCode());
        }
    }

    @Test void invalidMoveRequestsReturnStableBadRequestAndPreserveStoredGame() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class,FixedDoConfig.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            String id=createGame(base);
            String result=JSON.readTree(send("POST",base+"/"+id+"/throws","{}").body()).get("thrown").get("result").asText();
            assertEquals("DO",result);
            send("POST",base+"/"+id+"/result","{\"result\":\""+result+"\"}");
            assertErrorWithoutMutation(base,id,"POST",base+"/"+id+"/moves","{\"pieceId\":\"unknown\",\"destination\":1}","Invalid game command");
            assertErrorWithoutMutation(base,id,"POST",base+"/"+id+"/moves","{\"pieceId\":\"T1-P1\",\"destination\":28}","Invalid game command");
            assertErrorWithoutMutation(base,id,"POST",base+"/"+id+"/moves","{\"pieceId\":\"T1-P1\",\"destination\":99}","Invalid game command");
            assertErrorWithoutMutation(base,id,"POST",base+"/"+id+"/moves","{\"destination\":1}","Invalid game command");
            assertErrorWithoutMutation(base,id,"POST",base+"/"+id+"/moves","{ malformed json","Invalid game command");

            context.getBean(GameService.class).get(id,TEST_DEVICE_ID);
            GameState noMoves=context.getBean(GameRepository.class).findById(id);
            noMoves.teams.get(noMoves.activeTeam).pieces.forEach(piece->{piece.finished=true;piece.position=-2;});
            context.getBean(GameRepository.class).save(noMoves);
            HttpResponse<String> before=send("GET",base+"/"+id,null);
            HttpResponse<String> noCandidates=send("GET",base+"/"+id+"/moves?result="+result,null);
            assertError(noCandidates,400,"Command not allowed in the current game state");
            assertEquals(JSON.readTree(before.body()),JSON.readTree(send("GET",base+"/"+id,null).body()));
        }
    }

    @Test void missingResultAndFinishedGameCommandsReturnErrorsWithoutChangingStoredGame() throws Exception {
        try(ConfigurableApplicationContext context=new SpringApplicationBuilder(YutmaruApplication.class)
                .properties("server.port=0","server.shutdown=immediate","logging.level.root=ERROR").run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort(); String base="http://localhost:"+port+"/api/games";
            String id=createGame(base);
            assertErrorWithoutMutation(base,id,"POST",base+"/"+id+"/moves","{\"pieceId\":\"T1-P1\",\"destination\":1}","Command not allowed in the current game state");

            context.getBean(GameService.class).get(id,TEST_DEVICE_ID);
            GameState finished=context.getBean(GameRepository.class).findById(id); finished.status="FINISHED";
            context.getBean(GameRepository.class).save(finished);
            HttpResponse<String> before=send("GET",base+"/"+id,null);
            for(String[] command:new String[][]{
                    {"POST",base+"/"+id+"/throws","{}"},
                    {"POST",base+"/"+id+"/result","{\"result\":\"DO\"}"},
                    {"GET",base+"/"+id+"/moves?result=DO",null},
                    {"POST",base+"/"+id+"/moves","{\"pieceId\":\"T1-P1\",\"destination\":1}"}}) {
                HttpResponse<String> response=send(command[0],command[1],command[2]);
                assertError(response,400,"Command not allowed in the current game state");
                assertEquals(JSON.readTree(before.body()),JSON.readTree(send("GET",base+"/"+id,null).body()));
            }
        }
    }

    private String createGame(String base) throws Exception {
        HttpResponse<String> created=send("POST",base,"""
          {"teams":[{"name":"Blue","participants":["Min"]},{"name":"Red","participants":["Hong"]}],"piecesPerTeam":2,"backDoEnabled":false}
          """);
        assertEquals(200,created.statusCode(),"game creation response: "+created.body()); return JSON.readTree(created.body()).get("id").asText();
    }

    private void assertErrorWithoutMutation(String base,String id,String method,String url,String body,String message) throws Exception {
        JsonNode before=JSON.readTree(send("GET",base+"/"+id,null).body());
        assertError(send(method,url,body),400,message);
        assertEquals(before,JSON.readTree(send("GET",base+"/"+id,null).body()));
    }

    private void assertError(HttpResponse<String> response,int status,String message) throws Exception {
        assertEquals(status,response.statusCode()); JsonNode body=JSON.readTree(response.body());
        assertEquals(1,body.size()); assertTrue(body.has("error"));
        assertEquals(message,body.get("error").asText());
    }

    private HttpResponse<String> send(String method,String url,String body) throws Exception {
        HttpRequest.Builder request=HttpRequest.newBuilder(URI.create(url)).header("Content-Type","application/json").header("X-Yutmaru-Device-Id",TEST_DEVICE_ID);
        if(method.equals("GET")) request.GET(); else request.method(method,HttpRequest.BodyPublishers.ofString(body==null?"":body));
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendWithHeaders(String method,String url,String body,String key,String ifMatch) throws Exception {
        HttpRequest.Builder request=HttpRequest.newBuilder(URI.create(url)).header("Content-Type","application/json").header("X-Yutmaru-Device-Id",TEST_DEVICE_ID);
        if(key!=null) request.header("Idempotency-Key",key);
        if(ifMatch!=null) request.header("If-Match",ifMatch);
        if(method.equals("GET")) request.GET(); else request.method(method,HttpRequest.BodyPublishers.ofString(body==null?"":body));
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
}


