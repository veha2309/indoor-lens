package org.vicentric.indoorlens;

/** Coordinates belonging to the captured image, independent of later camera motion. */
final class ArGeometry {
    static float tablePatchDepth(int[] samples, int count) {
        if (count < 13) return Float.NaN;
        java.util.Arrays.sort(samples, 0, count);
        // A split patch can straddle the tabletop and the background.
        if (samples[count * 3 / 4] - samples[count / 4] > 160) return Float.NaN;
        return samples[count / 2] / 1000f;
    }

    static Findings.Box visibleImageBox(int rotation,float[] basis) {
        float ax=basis[2]-basis[0], ay=basis[3]-basis[1];
        float bx=basis[4]-basis[0], by=basis[5]-basis[1];
        float determinant=ax*by-ay*bx;
        if(!Float.isFinite(determinant) || Math.abs(determinant)<.0001f)
            return new Findings.Box(0,0,1,1);
        float left=1,top=1,right=0,bottom=0;
        for(int x=0;x<=1;x++)for(int y=0;y<=1;y++){
            float u=x-basis[0],v=y-basis[1];
            float[] point=rawPoint((u*by-v*bx)/determinant,(ax*v-ay*u)/determinant,(360-rotation)%360);
            left=Math.min(left,point[0]);right=Math.max(right,point[0]);
            top=Math.min(top,point[1]);bottom=Math.max(bottom,point[1]);
        }
        return new Findings.Box(Findings.clip(left),Findings.clip(top),Findings.clip(right),Findings.clip(bottom));
    }

    static float agreeingDepth(float[] depths,int count) {
        if(count<2)return Float.NaN;
        java.util.Arrays.sort(depths,0,count);
        // Require a strict majority when more than two patches returned depth.
        int needed=count/2+1;
        for(int i=0;i+needed<=count;i++){
            float near=depths[i],far=depths[i+needed-1];
            if(far-near<=Math.max(.2f,near*.1f))return depths[i+needed/2];
        }
        return Float.NaN;
    }

    static Findings.Box viewBox(Findings.Box box,int rotation,float[] basis) {
        float left=Float.POSITIVE_INFINITY,top=left,right=Float.NEGATIVE_INFINITY,bottom=right;
        for(float x:new float[]{box.left(),box.right()})for(float y:new float[]{box.top(),box.bottom()}){
            float[] raw=rawPoint(x,y,rotation);
            float u=basis[0]+raw[0]*(basis[2]-basis[0])+raw[1]*(basis[4]-basis[0]);
            float v=basis[1]+raw[0]*(basis[3]-basis[1])+raw[1]*(basis[5]-basis[1]);
            left=Math.min(left,u);right=Math.max(right,u);top=Math.min(top,v);bottom=Math.max(bottom,v);
        }
        return new Findings.Box(Findings.clip(left),Findings.clip(top),Findings.clip(right),Findings.clip(bottom));
    }

    static float[] rawPoint(float x, float y, int rotation) {
        return switch (rotation) {
            case 90 -> new float[]{y, 1 - x};
            case 180 -> new float[]{1 - x, 1 - y};
            case 270 -> new float[]{1 - y, x};
            default -> new float[]{x, y};
        };
    }

    static float[] cameraPoint(float x, float y, float depth, float[] focal, float[] principal) {
        if (!Float.isFinite(depth) || depth < .3f || depth > 7f
                || focal[0] <= 0 || focal[1] <= 0) return null;
        // Image y points down; OpenGL camera y points up and looks down negative z.
        return new float[]{(x - principal[0]) / focal[0] * depth,
            -(y - principal[1]) / focal[1] * depth, -depth};
    }

    static float distance(float[] a, float[] b) {
        float x=a[0]-b[0], y=a[1]-b[1], z=a[2]-b[2];
        return (float)Math.sqrt(x*x+y*y+z*z);
    }
}
