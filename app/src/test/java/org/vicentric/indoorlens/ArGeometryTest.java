package org.vicentric.indoorlens;

import org.junit.Test;
import static org.junit.Assert.*;

public class ArGeometryTest {
    @Test public void tabletopDepthPatchRejectsSparseAndSplitSurfaces() {
        int[] samples = new int[25];
        java.util.Arrays.fill(samples, 0, 13, 1200);
        assertTrue(Float.isNaN(ArGeometry.tablePatchDepth(samples, 12)));
        assertEquals(1.2f, ArGeometry.tablePatchDepth(samples, 13), .001f);
        java.util.Arrays.fill(samples, 13, 25, 2500);
        assertTrue(Float.isNaN(ArGeometry.tablePatchDepth(samples, 25)));
    }
    @Test public void portraitAnalysisUsesTheVisibleCropAndMapsItBackToThePreview(){
        float[] basis={1.25f,0,1.25f,1,-.25f,0};
        var crop=ArGeometry.visibleImageBox(90,basis);
        assertEquals(1f/6,crop.left(),.0001f);
        assertEquals(5f/6,crop.right(),.0001f);
        var screen=ArGeometry.viewBox(crop,90,basis);
        assertEquals(0,screen.left(),.0001f);assertEquals(1,screen.right(),.0001f);
        assertEquals(0,screen.top(),.0001f);assertEquals(1,screen.bottom(),.0001f);
    }
    @Test public void depthFallbackRequiresAgreementAndRejectsSplitSurfaces(){
        assertEquals(2f,ArGeometry.agreeingDepth(new float[]{5f,2f,1.95f,2.05f},4),.001f);
        assertTrue(Float.isNaN(ArGeometry.agreeingDepth(new float[]{2f,2.1f,5f,5.1f},4)));
        assertTrue(Float.isNaN(ArGeometry.agreeingDepth(new float[]{2f},1)));
    }
    @Test public void detectorRotationAndArPreviewMappingCancelForPortraitView(){
        var box=new Findings.Box(.2f,.3f,.4f,.8f);
        var mapped=ArGeometry.viewBox(box,90,new float[]{1,0,1,1,0,0});
        assertEquals(box.left(),mapped.left(),.0001f);
        assertEquals(box.top(),mapped.top(),.0001f);
        assertEquals(box.right(),mapped.right(),.0001f);
        assertEquals(box.bottom(),mapped.bottom(),.0001f);
    }
    @Test public void previewCropClipsBoundsWithoutExpandingBeyondViewport(){
        var mapped=ArGeometry.viewBox(new Findings.Box(.1f,.2f,.9f,.8f),0,
            new float[]{-.25f,0,1.25f,0,-.25f,1});
        assertEquals(0,mapped.left(),.0001f);assertEquals(1,mapped.right(),.0001f);
        assertEquals(.2f,mapped.top(),.0001f);assertEquals(.8f,mapped.bottom(),.0001f);
    }

    @Test public void portraitDetectionMapsBackToCapturedSensorImage() {
        assertArrayEquals(new float[]{.7f,.8f},ArGeometry.rawPoint(.2f,.7f,90),.0001f);
        assertArrayEquals(new float[]{.3f,.2f},ArGeometry.rawPoint(.2f,.7f,270),.0001f);
        assertArrayEquals(new float[]{.8f,.3f},ArGeometry.rawPoint(.2f,.7f,180),.0001f);
        assertArrayEquals(new float[]{.2f,.7f},ArGeometry.rawPoint(.2f,.7f,0),.0001f);
    }
    @Test public void depthIsCameraAxisDistanceRatherThanRayLength() {
        float[] focal={500,500},center={320,240};
        assertArrayEquals(new float[]{0,0,-2},ArGeometry.cameraPoint(320,240,2,focal,center),.0001f);
        assertArrayEquals(new float[]{1,1,-2},ArGeometry.cameraPoint(570,-10,2,focal,center),.0001f);
    }
    @Test public void missingOrUnsafeDepthCannotPlaceMarkers() {
        float[] focal={500,500},center={320,240};
        for(float depth:new float[]{0,-1,.2f,8,Float.NaN,Float.POSITIVE_INFINITY})
            assertNull(ArGeometry.cameraPoint(320,240,depth,focal,center));
        assertNull(ArGeometry.cameraPoint(320,240,2,new float[]{0,500},center));
    }
}
