package org.vicentric.indoorlens;

import android.graphics.Bitmap;
import android.media.Image;

/** Copies camera buffers quickly; pixel conversion belongs on the analysis worker. */
record YuvFrame(int width,int height,Plane y,Plane u,Plane v) {
    record Plane(byte[] bytes,int rowStride,int pixelStride) {
        int get(int x,int y){return bytes[y*rowStride+x*pixelStride]&255;}
        static Plane copy(Image.Plane plane){
            var buffer=plane.getBuffer().duplicate();byte[] bytes=new byte[buffer.remaining()];buffer.get(bytes);
            return new Plane(bytes,plane.getRowStride(),plane.getPixelStride());
        }
    }
    static YuvFrame copy(Image image){
        var planes=image.getPlanes();
        return new YuvFrame(image.getWidth(),image.getHeight(),Plane.copy(planes[0]),Plane.copy(planes[1]),Plane.copy(planes[2]));
    }
    int[] pixels(){
        int[] rgb=new int[width*height];
        for(int row=0;row<height;row++)for(int col=0;col<width;col++){
            int l=y.get(col,row)-16,cb=u.get(col/2,row/2)-128,cr=v.get(col/2,row/2)-128;
            int r=Math.max(0,Math.min(255,(298*l+409*cr+128)>>8));
            int g=Math.max(0,Math.min(255,(298*l-100*cb-208*cr+128)>>8));
            int b=Math.max(0,Math.min(255,(298*l+516*cb+128)>>8));
            rgb[row*width+col]=0xff000000|(r<<16)|(g<<8)|b;
        }
        return rgb;
    }
    Bitmap bitmap(){return Bitmap.createBitmap(pixels(),width,height,Bitmap.Config.ARGB_8888);}
}
