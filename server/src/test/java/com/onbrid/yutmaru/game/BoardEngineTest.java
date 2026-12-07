package com.onbrid.yutmaru.game;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import static org.junit.jupiter.api.Assertions.*;

class BoardEngineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ThrowResult[] RESULTS={ThrowResult.DO,ThrowResult.GAE,ThrowResult.GEOL,ThrowResult.YUT,ThrowResult.MO};

    @Test void all145ForwardResultsMatchSharedFixture() throws IOException {
        JsonNode fixture;
        try (InputStream input = getClass().getResourceAsStream("/forward-move-table.json")) {
            assertNotNull(input, "shared forward-move-table.json must be on the test classpath");
            fixture = JSON.readTree(input);
        }
        JsonNode results = fixture.get("results");
        assertNotNull(results);
        assertEquals(RESULTS.length, results.size());
        for (int col = 0; col < RESULTS.length; col++) {
            assertEquals(RESULTS[col].name(), results.get(col).asString(), "fixture result column " + col);
        }
        JsonNode rows = fixture.get("rows");
        assertNotNull(rows);
        assertEquals(29, rows.size(), "fixture rows must represent positions 0..28");
        int checked=0;
        for(int position=0;position<=28;position++) {
            JsonNode row = rows.get(position);
            assertNotNull(row, "missing row for position " + position);
            assertEquals(5, row.size(), "position " + position + " must have five results");
            for(int col=0;col<RESULTS.length;col++) {
                JsonNode expected = row.get(col);
                BoardEngine.Step actual=BoardEngine.move(position,RESULTS[col]);
                String context = "from " + position + " " + RESULTS[col];
                if(expected.isTextual()) {
                    assertEquals("FINISH", expected.asString(), context + " fixture value");
                    assertTrue(actual.finished(), context);
                    assertEquals(0, actual.position(), context + " finish destination");
                } else {
                    assertTrue(expected.isIntegralNumber(), context + " fixture value must be a number or FINISH");
                    int destination = expected.intValue();
                    assertTrue(destination >= 0 && destination <= 28, context + " fixture destination must be 0..28");
                    assertFalse(actual.finished(),context);
                    assertEquals(destination,actual.position(),context);
                }
                checked++;
            }
        }
        assertEquals(145,checked);
    }

    @Test void exactCenterStopAndPassUseDifferentContinuations() {
        assertEquals(java.util.List.of(22,23),BoardEngine.pathFrom(21).subList(0,2));
        assertEquals(23,BoardEngine.move(21,ThrowResult.GAE).position());
        assertEquals(27,BoardEngine.move(22,ThrowResult.DO).position());
        assertEquals(27,BoardEngine.move(10,ThrowResult.YUT).position());
        assertEquals(24,BoardEngine.move(5,ThrowResult.MO).position());
    }

    @Test void reverseRulesExposeExplicitBoundaryForUnspecifiedHistory() {
        var rules=new BoardEngine.BackDoRules(BoardEngine.NoPiecesPolicy.SPEND_ONLY,BoardEngine.StartBackDoPolicy.LAST_BEFORE_START);
        assertEquals(0,BoardEngine.reverseDestination(1,null,rules,false));
        assertEquals(19,BoardEngine.reverseDestination(0,null,rules,false));
        assertEquals(14,BoardEngine.reverseDestination(15,null,rules,false));
        assertThrows(IllegalArgumentException.class,()->BoardEngine.reverseDestination(22,null,rules,false));
    }

    @Test void reverseCandidatesFollowEachPiecesRecordedIncomingRoute() {
        var rules=new BoardEngine.BackDoRules(BoardEngine.NoPiecesPolicy.SPEND_ONLY,BoardEngine.StartBackDoPolicy.LAST_BEFORE_START);
        assertEquals(java.util.List.of(19),BoardEngine.reverseDestinations(0,java.util.List.of(18,19,0),rules,false));
        assertEquals(java.util.List.of(28),BoardEngine.reverseDestinations(0,java.util.List.of(27,28,0),rules,false));
        assertEquals(java.util.List.of(14),BoardEngine.reverseDestinations(15,java.util.List.of(14,15),rules,false));
        assertEquals(java.util.List.of(24),BoardEngine.reverseDestinations(15,java.util.List.of(23,24,15),rules,false));
        assertEquals(java.util.List.of(21),BoardEngine.reverseDestinations(22,java.util.List.of(20,21,22),rules,false));
        assertEquals(java.util.List.of(26),BoardEngine.reverseDestinations(22,java.util.List.of(25,26,22),rules,false));
    }

    @Test void backDoBranchCandidatesAtStartAndCenterMatchTheRecordedRoute() {
        var rules=new BoardEngine.BackDoRules(BoardEngine.NoPiecesPolicy.SPEND_ONLY,BoardEngine.StartBackDoPolicy.LAST_BEFORE_START);
        assertEquals(java.util.List.of(19),BoardEngine.reverseDestinations(0,java.util.List.of(18,19,0),rules,false));
        assertEquals(java.util.List.of(28),BoardEngine.reverseDestinations(0,java.util.List.of(27,28,0),rules,false));
        assertEquals(java.util.List.of(21),BoardEngine.reverseDestinations(22,java.util.List.of(20,21,22),rules,false));
        assertEquals(java.util.List.of(26),BoardEngine.reverseDestinations(22,java.util.List.of(25,26,22),rules,false));
    }

    @Test void oneForwardResultRecordsEveryTraversedAdjacentSquare() {
        assertEquals(java.util.List.of(21,22),BoardEngine.forwardPath(20,ThrowResult.GAE));
        assertEquals(java.util.List.of(22,23,24,15),BoardEngine.forwardPath(21,ThrowResult.YUT));
        assertEquals(java.util.List.of(1,2,3,4,5),BoardEngine.entryPath(ThrowResult.MO));
    }
}
