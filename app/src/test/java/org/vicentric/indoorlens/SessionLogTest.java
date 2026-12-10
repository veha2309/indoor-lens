package org.vicentric.indoorlens;

import org.junit.Test;
import static org.junit.Assert.*;

public class SessionLogTest {
    @Test public void exportKeepsRecentEventsInOrderAndDropsOldEntries() {
        var log = new SessionLog();
        for (int i = 0; i <= 500; i++) log.add(i, "event=" + i);
        String snapshot = log.snapshot();
        assertTrue(snapshot.startsWith("1 ms  event=1\n"));
        assertTrue(snapshot.endsWith("500 ms  event=500\n"));
        assertEquals(500, snapshot.split("\n").length);
    }
}
