package cn.l6.avm;

import java.nio.*;
import static android.opengl.GLES20.*;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;

// Existing meshes meet exactly. Reproject a narrow shared ground strip at each corner.
final class Seams {
    static final int LENGTH=80, WIDTH=24, STRIDE=7;
    final FloatBuffer[] bands=new FloatBuffer[4];
    final int program,matrix,reverse,balance;
    final Engine engine;

    Seams(Engine e){
        engine=e;
        for(int i=0;i<4;i++)bands[i]=band(i%2,2+i/2);
        program=glCreateProgram();
        glAttachShader(program,e.shader(GL_VERTEX_SHADER,
            "attribute vec4 pos; attribute vec3 other; uniform mat4 m; uniform float reverse;"+
            "varying vec2 uv; varying float w; void main(){"+
            "gl_Position=vec4(pos.x*2.-1.,1.-pos.y*2.,0.,1.);"+
            "vec2 q=mix(pos.zw,other.xy,reverse);"+
            "uv=(m*vec4(q.x,1.-q.y,0.,1.)).xy; w=mix(1.-other.z,other.z,reverse);}"));
        glAttachShader(program,e.shader(GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float;"+
            "uniform samplerExternalOES cam; uniform float balance;"+
            "varying vec2 uv; varying float w;"+
            "void main(){vec3 x=texture2D(cam,uv).rgb; vec3 base=x*w;"+
            // Broaden the transition of low frequency RGB, preserving fine edge detail.
            "if(balance>0.5){vec2 h=vec2(.012,0.),v=vec2(0.,.019);"+
            "vec3 mean=.25*(texture2D(cam,uv+h).rgb+texture2D(cam,uv-h).rgb+"+
            "texture2D(cam,uv+v).rgb+texture2D(cam,uv-v).rgb);"+
            "base+=mean*(1.-2.*w)*w*(1.-w); }"+
            "gl_FragColor=vec4(base,w);}"));
        glBindAttribLocation(program,0,"pos");glBindAttribLocation(program,1,"other");
        glLinkProgram(program);
        int[] ok={0};glGetProgramiv(program,GL_LINK_STATUS,ok,0);
        if(ok[0]==0)throw new IllegalStateException(glGetProgramInfoLog(program));
        glUseProgram(program);
        matrix=glGetUniformLocation(program,"m");
        reverse=glGetUniformLocation(program,"reverse");
        balance=glGetUniformLocation(program,"balance");
        glUseProgram(e.program);
    }
    void project(int id,double x,double y,float[] out){
        double[] r=engine.rot[id],t=engine.trans[id];
        ProjectionMath.sample(engine.cal[id],r[0]*x+r[1]*y+t[0],r[3]*x+r[4]*y+t[1],
                r[6]*x+r[7]*y+t[2],out);
    }
    FloatBuffer band(int side,int end){
        FloatBuffer out=ByteBuffer.allocateDirect(LENGTH*WIDTH*6*STRIDE*4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        float[][] points=new float[(LENGTH+1)*(WIDTH+1)][STRIDE];
        float[] a=new float[4],b=new float[4];
        for(int i=0;i<=LENGTH;i++)for(int j=0;j<=WIDTH;j++){
            double distance=2400.*i/LENGTH,offset=2.*j/WIDTH-1;
            double along=distance+offset*Math.min(320,distance);
            double x=side==0?1650-distance:3550+distance;
            double y=end==2?1640-along:6310+along;
            project(side,x,y,a);project(end,x,y,b);
            float[] p=points[i*(WIDTH+1)+j];
            p[0]=(float)((x+700)/6600);p[1]=(float)((y+500)/9000);
            p[2]=a[2];p[3]=a[3];p[4]=b[2];p[5]=b[3];p[6]=(float)Feather.weight(offset);
        }
        for(int i=0;i<LENGTH;i++)for(int j=0;j<WIDTH;j++){
            int k=i*(WIDTH+1)+j,l=k+WIDTH+1;
            out.put(points[k]).put(points[l]).put(points[k+1]);
            out.put(points[k+1]).put(points[l]).put(points[l+1]);
        }
        out.flip();return out;
    }
    // Single external sampler per pass also supports drivers with limited OES units.
    void draw(boolean enabled){
        glUseProgram(program);glEnableVertexAttribArray(1);
        glUniform1f(balance,enabled?1:0);
        glBlendFunc(GL_ONE,GL_ONE);
        for(int pass=0;pass<2;pass++){
            if(pass==1)glEnable(GL_BLEND);
            glUniform1f(reverse,pass);
            for(int i=0;i<4;i++){
                int id=pass==0?i%2:2+i/2;
                glBindTexture(GL_TEXTURE_EXTERNAL_OES,engine.tex[id]);
                glUniformMatrix4fv(matrix,1,false,engine.mat[id],0);
                FloatBuffer b=bands[i];
                b.position(0);glVertexAttribPointer(0,4,GL_FLOAT,false,STRIDE*4,b);
                b.position(4);glVertexAttribPointer(1,3,GL_FLOAT,false,STRIDE*4,b);
                glDrawArrays(GL_TRIANGLES,0,b.capacity()/STRIDE);
            }
        }
        glDisable(GL_BLEND);glDisableVertexAttribArray(1);glUseProgram(engine.program);
    }
}
