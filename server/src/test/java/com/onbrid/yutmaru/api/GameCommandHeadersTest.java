package com.onbrid.yutmaru.api;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GameCommandHeadersTest {
    @Test void acceptsVisibleAsciiKeyAndCanonicalVersionTag() {
        assertEquals(new GameCommandHeaders("abc-._~",12),GameCommandHeaders.parse("abc-._~","\"v12\""));
    }

    @Test void rejectsMissingPairMalformedVersionAndNonVisibleAsciiKeys() {
        assertNull(GameCommandHeaders.parse(null,null));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("key",null));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse(null,"\"v0\""));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("key","v0"));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("key","W/\"v0\""));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("key with space","\"v0\""));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("key\t","\"v0\""));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("한글","\"v0\""));
        assertThrows(IllegalArgumentException.class,()->GameCommandHeaders.parse("x".repeat(81),"\"v0\""));
    }
}
