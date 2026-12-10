package org.vicentric.indoorlens;

import org.junit.Test;
import static org.junit.Assert.*;

public class YuvFrameTest {
    @Test public void paddedRowsAndShortFinalRowConvertWithoutAndroidImageAccess(){
        var y=new YuvFrame.Plane(new byte[]{16,(byte)235,0,0,(byte)235,16},4,1);
        var chroma=new YuvFrame.Plane(new byte[]{(byte)128},1,1);
        assertArrayEquals(new int[]{0xff000000,0xffffffff,0xffffffff,0xff000000},
            new YuvFrame(2,2,y,chroma,chroma).pixels());
    }
    @Test public void interleavedChromaStrideAndUvOrderArePreserved(){
        var y=new YuvFrame.Plane(new byte[]{82,82,82,82,0,0,82,82,82,82},6,1);
        var u=new YuvFrame.Plane(new byte[]{90,0,(byte)240},4,2);
        var v=new YuvFrame.Plane(new byte[]{(byte)240,0,110},4,2);
        int[] rgb=new YuvFrame(4,2,y,u,v).pixels();
        assertTrue(((rgb[0]>>16)&255)>250);
        assertTrue((rgb[0]&255)<5);
        assertTrue((rgb[2]&255)>250);
        assertTrue(((rgb[2]>>16)&255)<60);
        assertEquals(rgb[0],rgb[4]);assertEquals(rgb[2],rgb[6]);
    }
}
