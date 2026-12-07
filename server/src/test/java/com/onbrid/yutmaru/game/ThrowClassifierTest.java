package com.onbrid.yutmaru.game;

import org.junit.jupiter.api.Test;
import java.util.EnumMap;
import static org.junit.jupiter.api.Assertions.*;

class ThrowClassifierTest {
    @Test void allSixteenFaceCombinationsAreListedAndClassified() {
        assertEquals(16,ThrowClassifier.ALL_16.size());
        assertEquals(16,ThrowClassifier.ALL_16.stream().map(ThrowClassifier.Combination::faces).distinct().count());
        var normal=new EnumMap<ThrowResult,Integer>(ThrowResult.class); var marked=new EnumMap<ThrowResult,Integer>(ThrowResult.class);
        for(var combination:ThrowClassifier.ALL_16) {
            assertEquals(combination.normal(),ThrowClassifier.classify(combination.faces(),1,false));
            ThrowResult enabled=ThrowClassifier.classify(combination.faces(),1,true);
            assertEquals(combination.faces().equals("BFFF")?ThrowResult.BACK_DO:combination.normal(),enabled);
            normal.merge(combination.normal(),1,Integer::sum); marked.merge(enabled,1,Integer::sum);
        }
        assertEquals(4,normal.get(ThrowResult.DO)); assertEquals(6,normal.get(ThrowResult.GAE));
        assertEquals(4,normal.get(ThrowResult.GEOL)); assertEquals(1,normal.get(ThrowResult.YUT)); assertEquals(1,normal.get(ThrowResult.MO));
        assertEquals(3,marked.get(ThrowResult.DO)); assertEquals(1,marked.get(ThrowResult.BACK_DO));
        assertEquals(6,marked.get(ThrowResult.GAE)); assertEquals(4,marked.get(ThrowResult.GEOL));
        assertEquals(1,marked.get(ThrowResult.YUT)); assertEquals(1,marked.get(ThrowResult.MO));
    }

    @Test void markedStickIsFixedAndBackDoOnlyMatchesItsMarkedOneBackCombination() {
        assertEquals(ThrowResult.BACK_DO,ThrowClassifier.classify("BFFF",1,true));
        assertEquals(ThrowResult.DO,ThrowClassifier.classify("FBFF",1,true));
        assertEquals(ThrowResult.BACK_DO,ThrowClassifier.classify("FBFF",2,true));
        assertThrows(IllegalArgumentException.class,()->ThrowClassifier.classify("FFFFF",1,true));
    }
}
