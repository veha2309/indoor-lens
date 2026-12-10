package org.vicentric.indoorlens;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import java.nio.*;

/** Minimal external-camera-texture renderer; no virtual geometry or lighting passes. */
final class ArBackground {
    private int program, texture;
    private int positionAttribute, uvAttribute, cameraUniform;
    private boolean coordinatesReady;
    private final FloatBuffer vertices = buffer(new float[]{-1,-1, 1,-1, -1,1, 1,1});
    private final FloatBuffer uv = buffer(new float[8]);
    static FloatBuffer buffer(float[] data) {
        var result=ByteBuffer.allocateDirect(data.length*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        result.put(data).rewind();return result;
    }
    void create() {
        coordinatesReady = false;
        int[] textures=new int[1];GLES20.glGenTextures(1,textures,0);texture=textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,texture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
        program=GLES20.glCreateProgram();
        int vertex=shader(GLES20.GL_VERTEX_SHADER,"attribute vec2 p; attribute vec2 uv; varying vec2 t; void main(){gl_Position=vec4(p,0.,1.);t=uv;}");
        int fragment=shader(GLES20.GL_FRAGMENT_SHADER,"#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES camera; varying vec2 t; void main(){gl_FragColor=texture2D(camera,t);}");
        GLES20.glAttachShader(program,vertex);GLES20.glAttachShader(program,fragment);GLES20.glLinkProgram(program);
        int[] ok=new int[1];GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,ok,0);
        GLES20.glDeleteShader(vertex);GLES20.glDeleteShader(fragment);
        if(ok[0]==0)throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
        positionAttribute = GLES20.glGetAttribLocation(program,"p");
        uvAttribute = GLES20.glGetAttribLocation(program,"uv");
        cameraUniform = GLES20.glGetUniformLocation(program,"camera");
    }
    int texture(){return texture;}
    void draw(Frame frame, boolean geometryChanged) {
        if(frame.getTimestamp()==0)return;
        if(geometryChanged)coordinatesReady=false;
        if(!coordinatesReady || frame.hasDisplayGeometryChanged()){
            vertices.rewind();uv.rewind();
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,vertices,
                Coordinates2d.TEXTURE_NORMALIZED,uv);
            coordinatesReady=true;
        }
        vertices.rewind();uv.rewind();
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,texture);
        GLES20.glUniform1i(cameraUniform,0);
        int p=positionAttribute,t=uvAttribute;
        GLES20.glEnableVertexAttribArray(p);GLES20.glEnableVertexAttribArray(t);
        GLES20.glVertexAttribPointer(p,2,GLES20.GL_FLOAT,false,0,vertices);
        GLES20.glVertexAttribPointer(t,2,GLES20.GL_FLOAT,false,0,uv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        GLES20.glDisableVertexAttribArray(p);GLES20.glDisableVertexAttribArray(t);
    }
    private int shader(int type,String source) {
        int shader=GLES20.glCreateShader(type);GLES20.glShaderSource(shader,source);GLES20.glCompileShader(shader);
        int[] ok=new int[1];GLES20.glGetShaderiv(shader,GLES20.GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException(GLES20.glGetShaderInfoLog(shader));
        return shader;
    }
}
