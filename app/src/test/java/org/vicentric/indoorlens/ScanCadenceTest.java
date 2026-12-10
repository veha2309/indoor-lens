package org.vicentric.indoorlens;

import org.junit.Test;
import static org.junit.Assert.*;

public class ScanCadenceTest {
    @Test public void moderateHeatDoesNotAddSeveralSecondsToAShortScan(){
        assertEquals(2000,ScanCadence.nextReady(1000,1650,2,false,false));
        assertEquals(2100,ScanCadence.nextReady(1000,1650,2,false,true));
    }
    @Test public void slowScansStillGetIdleTimeAndNeverQueueCatchUpScans(){
        assertEquals(2380,ScanCadence.nextReady(1000,2300,0,false,false));
        assertEquals(2450,ScanCadence.nextReady(1000,2300,0,false,true));
    }
    @Test public void severeHeatAndBatterySaverRetainLongerBreaks(){
        assertEquals(3200,ScanCadence.nextReady(1000,1650,3,false,false));
        assertEquals(5000,ScanCadence.nextReady(1000,1650,4,false,true));
        assertEquals(2600,ScanCadence.nextReady(1000,1650,0,true,false));
    }
}
