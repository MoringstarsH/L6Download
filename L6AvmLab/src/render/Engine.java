package cn.l6.avm;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.hardware.camera2.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import android.opengl.GLSurfaceView;
import static android.opengl.GLES20.*;
import static android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
import java.nio.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

final class Engine implements GLSurfaceView.Renderer {
  final Surround host;
  final Handler h;
  final GLSurfaceView view;
  final CameraRigCoordinator coord;
  final CameraRig rig;
  final String[] names={"left","right","front","back"};
  Seams seams;
  ProjectionMath projection;
  CameraTuningProfile previous;
  static final int[] SIGNS={-1,1}, TRACK_X={690,910}, MARK_D={500,1000,2000};
  final double[] xy=new double[2], ray=new double[3];
  final Object surfaceLock=new Object();
  final Runnable ticker=this::tick;
  boolean live;volatile boolean dead;long begin=SystemClock.elapsedRealtime(),lastTick=begin;
  Surface[] surfaces=new Surface[4];SurfaceTexture[] st=new SurfaceTexture[4];
  AtomicIntegerArray counts=new AtomicIntegerArray(4);
  FloatBuffer[] mesh=new FloatBuffer[4];float[][] mat=new float[4][16];int[] tex=new int[4];
  FloatBuffer[] flat=new FloatBuffer[3];
  double[][] rot=new double[4][9];double[][] cal=new double[4][8];
  int key=-1;
  double[][] trans=new double[4][3];
  int paint;
  FloatBuffer[] marks=new FloatBuffer[2];
  // Ground plane in factory calibration coordinates. Illustrative dimensions only.
  final AckermannTrajectory path=new AckermannTrajectory();
  final double[] ground=new double[2];
  double curvature,cachedAngle=Double.NaN;
  int color;
  boolean clipped;
  void point(FloatBuffer b,int id,boolean bird,boolean axleOrigin,double lateral,double dist,double alpha){
   double x,y,bumperDist;
   if(axleOrigin){
    path.groundPoint(id==3,curvature,lateral,dist,ground);
    x=ground[0];y=ground[1];
    bumperDist=dist-(id==2?AckermannTrajectory.FRONT_OVERHANG_MM:AckermannTrajectory.REAR_OVERHANG_MM);
   }else{
    x=AckermannTrajectory.CENTER_X_MM+lateral;
    y=id==2?AckermannTrajectory.FRONT_BUMPER_Y_MM-dist:AckermannTrajectory.REAR_BUMPER_Y_MM+dist;
    bumperDist=dist;
   }
   double u=(x+700)/6600,v=(y+500)/9000;
   if(!bird){
    double[] r=rot[id],t=trans[id];
    double X=r[0]*x+r[1]*y+t[0],Y=r[3]*x+r[4]*y+t[1],Z=r[6]*x+r[7]*y+t[2];
    if(!projection.screen(X,Y,Z,xy)||!Double.isFinite(xy[0]+xy[1])||
       Math.abs(xy[0])>8||Math.abs(xy[1])>8){clipped=true;return;}
    u=xy[0]; v=xy[1];
   }
   double fade=bird?1:Math.min(1,Math.max(0,(4500-bumperDist)/2600));
   b.put((float)u).put((float)v).put((float)(alpha*fade)).put(color);
  }
  void strip(FloatBuffer b,int id,boolean bird,boolean axleOrigin,double x1,double x2,double near,double far,double opacity){
   for(double d=near;d<far;d+=90){
    int start=b.position();clipped=false;
    double e=Math.min(d+90,far);
    point(b,id,bird,axleOrigin,x1,d,opacity);point(b,id,bird,axleOrigin,x2,d,opacity);point(b,id,bird,axleOrigin,x2,e,opacity);
    point(b,id,bird,axleOrigin,x1,d,opacity);point(b,id,bird,axleOrigin,x2,e,opacity);point(b,id,bird,axleOrigin,x1,e,opacity);
    if(clipped)b.position(start);
   }
  }
  FloatBuffer lines(int id,boolean bird,boolean mirror){
   FloatBuffer b=marks[bird?1:0];
   if(b==null)b=ByteBuffer.allocateDirect(110000).order(ByteOrder.nativeOrder()).asFloatBuffer();
   b.clear();
   double dynamic=curvature;
   double overhang=id==2?AckermannTrajectory.FRONT_OVERHANG_MM:AckermannTrajectory.REAR_OVERHANG_MM;
   double near=overhang+(bird?0:(id==2?260:440)),far=overhang+(bird?2200:4500);
   for(int sign:SIGNS){
    curvature=dynamic;color=0;
    strip(b,id,bird,true,690*sign,910*sign,near,far,.32);
    for(int x:TRACK_X){
     double half=bird?19:14;
     strip(b,id,bird,true,(x-half)*sign,(x+half)*sign,near,far,.93);
    }
    curvature=0;
    if(dynamic!=0)strip(b,id,bird,true,790*sign,822*sign,near,far,.52);
    for(int d:MARK_D){
     color=d==500?2:d==1000?1:0;
     strip(b,id,bird,false,525*sign,940*sign,d,d+42,.97);
    }
   }
   curvature=dynamic;
   b.flip();return b;
  }
  void overlay(FloatBuffer b,int x,int y,int width,int high){
   glViewport(x,y,width,high);glUseProgram(paint);glEnable(GL_BLEND);
   glBlendFunc(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA);
   glVertexAttribPointer(0,4,GL_FLOAT,false,0,b);glDrawArrays(GL_TRIANGLES,0,b.limit()/4);
   glDisable(GL_BLEND);glUseProgram(program);
  }
  final float[][] grid=new float[81*61][4];
  // Virtual pinhole, using the measured fisheye polynomial.
  FloatBuffer rectified(int id,int width,int high,boolean wheel){
   double[] c=cal[id];
   int nx=80,ny=60;

   double ratio=(double)width/high;
   for(int y=0;y<=ny;y++)for(int x=0;x<=nx;x++){
    double u=(double)x/nx,v=(double)y/ny;
    double X,Y,Z;
    if(!wheel){
     projection.ray(u,v,ray);
     X=ray[0];Y=ray[1];Z=ray[2];
    }else{
     // World axes: x to vehicle right, y toward rear, z down.
     double sign=id==0?-1:1, yaw=sign*.245, down=.82;
     double dx=(2*u-1)*1.14*Math.min(1,ratio);
     double dy=(2*v-1)*1.14/Math.max(1,ratio);
     double along=Math.cos(down)-dy*Math.sin(down);
     double wx=dx*Math.cos(yaw)+along*Math.sin(yaw);
     double wy=along*Math.cos(yaw)-dx*Math.sin(yaw);
     double wz=Math.sin(down)+dy*Math.cos(down);
     double[] R=rot[id];
     X=R[0]*wx+R[1]*wy+R[2]*wz;
     Y=R[3]*wx+R[4]*wy+R[5]*wz;
     Z=R[6]*wx+R[7]*wy+R[8]*wz;
    }
    float[] pt=grid[y*(nx+1)+x];
    pt[0]=(float)u;pt[1]=(float)v;
    if(wheel)ProjectionMath.sample(c,X,Y,Z,pt);
    else ProjectionMath.mainSample(c,X,Y,Z,pt);
   }
   FloatBuffer out=flat[wheel?id:2];
   if(out==null)out=ByteBuffer.allocateDirect(nx*ny*96).order(ByteOrder.nativeOrder()).asFloatBuffer();
   out.clear();
   for(int y=0;y<ny;y++)for(int x=0;x<nx;x++){
    int i=y*(nx+1)+x,j=i+nx+1;
    out.put(grid[i]).put(grid[j]).put(grid[i+1]).put(grid[j]).put(grid[j+1]).put(grid[i+1]);
   }
   out.position(0);return out;
  }
  int program,w,height,transform;boolean initialized;
  Engine(Surround host,boolean l){
   this.host=host;h=host.h;live=l;
   view=new GLSurfaceView(host);
   coord=new CameraRigCoordinator(live,host.preemptionGate);
   rig=new CameraRig(host,host.cameras,surfaces,coord,view::requestRender);
   view.setEGLContextClientVersion(2);
   view.setRenderer(this);view.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
  }
  void fail(String why){h.post(()->{if(!dead&&host.current==this)host.failure(why);});}
  void release(){
   synchronized(surfaceLock){
    for(int i=0;i<4;i++){
     if(st[i]!=null){
      try{st[i].setOnFrameAvailableListener(null);}catch(RuntimeException ignored){}
     }
     if(surfaces[i]!=null){
      try{surfaces[i].release();}catch(RuntimeException ignored){}
      surfaces[i]=null;
     }
     if(st[i]!=null){
      try{st[i].release();}catch(RuntimeException ignored){}
      st[i]=null;
     }
    }
   }
  }
  void tick(){
   if(dead||host.current!=this||coord.isPreempted())return;
   long now=SystemClock.elapsedRealtime(),elapsed=now-begin;

   StringBuilder fps=new StringBuilder(32);
   long span=Math.max(1,now-lastTick);
   for(int i=0;i<4;i++){
    long t=coord.seen(i);
    if(!live&&t==0&&elapsed>9000){fail("ID "+i+" 无帧或断流，已停止全部预览");return;}
    fps.append("  ").append(Math.round(counts.getAndSet(i,0)*1000f/span));
   }
   lastTick=now;
   StringBuilder issue=new StringBuilder();int exhausted=0;
   if(live)for(int i=0;i<4;i++){
    CameraHealth slot=rig.health[i];
    if(slot.exhausted)exhausted++;
    if(slot.status!=CameraHealth.Status.STREAMING)
     issue.append(Controls.DIRECTIONS[i]).append(slot.exhausted?" 暂停 ":" 重连中 ");
   }
   if(exhausted==4){fail("四路均不可用");return;}
   host.status(live?(issue.length()==0?"四路实时":issue.toString().trim()):"离线样片 · 非实时",
      live?"左 / 右 / 前 / 后   "+fps+" FPS":"静态样片 · 无相机帧率");
   h.postDelayed(ticker,1000);
  }
  int shader(int type,String src){
   int n=glCreateShader(type);glShaderSource(n,src);glCompileShader(n);int[] ok={0};glGetShaderiv(n,GL_COMPILE_STATUS,ok,0);if(ok[0]==0)throw new RuntimeException(glGetShaderInfoLog(n));return n;
  }
  public void onSurfaceCreated(GL10 unused,EGLConfig cfg){
   if(dead)return;
   try{
    if(initialized){fail("图形环境已重置，请重新开始");return;}initialized=true;
    program=glCreateProgram();
    glAttachShader(program,shader(GL_VERTEX_SHADER,"attribute vec4 a; varying vec2 uv; void main(){gl_Position=vec4(a.x*2.-1.,1.-a.y*2.,0.,1.);uv=a.zw;}"));
    glAttachShader(program,shader(GL_FRAGMENT_SHADER,"#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES cam; uniform mat4 m; varying vec2 uv; void main(){if(uv.x<0.||uv.y<0.||uv.x>1.||uv.y>1.)discard;gl_FragColor=texture2D(cam,(m*vec4(uv.x,1.-uv.y,0.,1.)).xy);}"));
    glBindAttribLocation(program,0,"a");glLinkProgram(program);int[] ok={0};glGetProgramiv(program,GL_LINK_STATUS,ok,0);if(ok[0]==0)throw new RuntimeException(glGetProgramInfoLog(program));
    paint=glCreateProgram();
    glAttachShader(paint,shader(GL_VERTEX_SHADER,"attribute vec4 pt; varying lowp vec4 rgba; void main(){gl_Position=vec4(pt.x*2.-1.,1.-pt.y*2.,0.,1.); rgba=vec4(1.,pt.w>1.5?.11:pt.w>.5?.48:.82,.025,pt.z);}"));
    glAttachShader(paint,shader(GL_FRAGMENT_SHADER,"precision mediump float; varying lowp vec4 rgba; void main(){gl_FragColor=rgba;}"));
    glBindAttribLocation(paint,0,"pt");glLinkProgram(paint);glGetProgramiv(paint,GL_LINK_STATUS,ok,0);if(ok[0]==0)throw new RuntimeException(glGetProgramInfoLog(paint));
    glUseProgram(program);transform=glGetUniformLocation(program,"m");glEnableVertexAttribArray(0);
    try(InputStream src=host.getAssets().open("params.json")){
     java.util.Scanner sc=new java.util.Scanner(src,"UTF-8").useDelimiter("\\A");
     org.json.JSONArray list=new org.json.JSONArray(sc.next());
     for(int i=0;i<4;i++)for(int j=0;j<3;j++)trans[i][j]=list.getJSONObject(i).getJSONArray("tvec").getDouble(j);
     for(int i=0;i<4;i++)for(int j=0;j<9;j++)rot[i][j]=list.getJSONObject(i).getJSONArray("rotation").getDouble(j);
     for(int i=0;i<4;i++)for(int j=0;j<8;j++)cal[i][j]=list.getJSONObject(i).getJSONArray(j<4?"fx_fy_cx_cy":"k").getDouble(j%4);
    }
    glGenTextures(4,tex,0);
    for(int k=0;k<4;k++){
     final int i=k;
     try(InputStream in=host.getAssets().open(names[i]+".mesh")){
      byte[] data=new byte[64*128*6*16];new DataInputStream(in).readFully(data);
      ByteBuffer b=ByteBuffer.allocateDirect(data.length).order(ByteOrder.LITTLE_ENDIAN);b.put(data);b.position(0);mesh[i]=b.asFloatBuffer();
     }
     int t=GL_TEXTURE_EXTERNAL_OES;glBindTexture(t,tex[i]);glTexParameteri(t,GL_TEXTURE_MIN_FILTER,GL_LINEAR);glTexParameteri(t,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
     glTexParameteri(t,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTexParameteri(t,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
     SurfaceTexture texture=new SurfaceTexture(tex[i]);texture.setDefaultBufferSize(1280,800);
     texture.setOnFrameAvailableListener(s->{if(!dead&&coord.onFrameAvailable(i))view.requestRender();},h);
     Surface surface=new Surface(texture);
     synchronized(surfaceLock){
      if(dead){
       texture.setOnFrameAvailableListener(null);
       surface.release();texture.release();
       return;
      }
      st[i]=texture;surfaces[i]=surface;
     }
     if(!live)try(InputStream file=host.getAssets().open(names[i]+".jpg")){
      Bitmap bmp=BitmapFactory.decodeStream(file);
      if(bmp!=null)try{
       Canvas c=surface.lockCanvas(null);c.drawBitmap(bmp,null,new Rect(0,0,1280,800),null);surface.unlockCanvasAndPost(c);
      }finally{bmp.recycle();}
     }
    }
    seams=new Seams(this);
    if(live&&!dead)rig.start();
   }catch(Exception x){fail(x.toString());}
  }
  public void onSurfaceChanged(GL10 g,int x,int y){w=x;height=y;key=-1;}
  void draw(int i,FloatBuffer b,int x,int y,int width,int high){
   glViewport(x,y,width,high);glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex[i]);glUniformMatrix4fv(transform,1,false,mat[i],0);
   glVertexAttribPointer(0,4,GL_FLOAT,false,0,b);glDrawArrays(GL_TRIANGLES,0,b.capacity()/4);
  }
  public void onDrawFrame(GL10 g){
   glClearColor(.035f,.07f,.11f,1);glClear(GL_COLOR_BUFFER_BIT);
   if(dead||w<=0||height<=0||surfaces[3]==null||st[3]==null)return;
   try{
    int mask=0;
    for(int i=0;i<4;i++){
     int frameEpoch=coord.consumePendingFrame(i);
     if(frameEpoch!=0){
      int tokenForEpoch=coord.tokenForEpoch(i,frameEpoch);
      try{
       st[i].updateTexImage();st[i].getTransformMatrix(mat[i]);
       if(coord.acceptRenderedFrame(i,frameEpoch,st[i].getTimestamp(),SystemClock.elapsedRealtime()))
        counts.incrementAndGet(i);
      }catch(RuntimeException x){
       if(!live)throw x;
       coord.clearSeen(i);rig.textureFailed(i,tokenForEpoch);
      }
     }
     if(coord.isRenderable(i))mask|=1<<i;
    }
    if(mask==0)return;
    int lower=Math.round(height*.46f),upper=height-lower-2;
    if(lower<=0||upper<=0)return;
    int side=Math.round(w*.37f),mid=w-2*side;
    State.Snapshot frame=host.state.frame;
    int id=frame.id;
    boolean rev=frame.flip,show=frame.guides&&id>=2;
    int next=id+(rev?8:0);
    if(key<0){
     flat[0]=rectified(0,side,lower,true);
     flat[1]=rectified(1,side,lower,true);
    }
    if(key!=next||previous!=frame.profile){
     projection=new ProjectionMath(id,(double)w/upper,rev,frame.profile);
     flat[2]=rectified(id,w,upper,false);
    }
    if(key!=next||previous!=frame.profile||Double.compare(cachedAngle,frame.angle)!=0){
     cachedAngle=frame.angle;
     curvature=path.curvature(frame.angle);
     if(id>=2){marks[0]=lines(id,false,id==3&&rev);marks[1]=lines(id,true,false);}
     key=next;previous=frame.profile;
    }
    if((mask&(1<<id))!=0)draw(id,flat[2],0,lower+2,w,upper);
    if(show&&marks[0]!=null&&(mask&(1<<id))!=0)overlay(marks[0],0,lower+2,w,upper);
    if((mask&1)!=0)draw(0,flat[0],0,0,side-1,lower);
    if((mask&2)!=0)draw(1,flat[1],w-side+1,0,side-1,lower);
    int mw=Math.max(mid,(lower*11+14)/15),mh=Math.max(lower,(mid*15+10)/11);
    glEnable(GL_SCISSOR_TEST);glScissor(side+1,0,mid-2,lower);
    for(int i=0;i<4;i++)if((mask&(1<<i))!=0)draw(i,mesh[i],(w-mw)/2,(lower-mh)/2,mw,mh);
    if(mask==15&&seams!=null)seams.draw(frame.balance);
    if(show&&marks[1]!=null&&(mask&(1<<id))!=0)overlay(marks[1],(w-mw)/2,(lower-mh)/2,mw,mh);
    glDisable(GL_SCISSOR_TEST);
    if(glGetError()!=GL_NO_ERROR)fail("GPU 绘制失败");
   }catch(Exception ex){fail(ex.toString());}
  }
 }
