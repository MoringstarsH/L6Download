package cn.l6.avmlab;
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

public class Surround extends Activity {
 final String[] names={"left","right","front","back"};
 final int dark=0xff08121d,blue=0xff183047,cyan=0xff60edce;
 Handler h=new Handler(Looper.getMainLooper());
 FrameLayout stage;
 TextView status,info;
 Engine current;
 float scale(){return Math.max(1f,Math.min(1.8f,getResources().getConfiguration().screenWidthDp/720f));}
 int dp(int v){return Math.round(getResources().getDisplayMetrics().density*scale()*v);}
 TextView label(String s,int color,int size){
  TextView v=new TextView(this);v.setText(s);v.setGravity(17);v.setTextColor(color);v.setTextSize(size*scale());return v;
 }
 void button(LinearLayout bar,String s,int color,Runnable r){
  TextView b=label(s,color==cyan?dark:Color.WHITE,16);b.setBackgroundColor(color);b.setOnClickListener(v->r.run());
  LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-1,1);p.setMargins(dp(2),0,dp(2),0);bar.addView(b,p);
 }
 public void onCreate(Bundle b){
  super.onCreate(b);getWindow().setStatusBarColor(dark);
  root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(dark);root.setPadding(dp(6),0,dp(6),dp(6));setContentView(root);
  root.addView(label("L6  /  AVM LAB     0.4.3     ·     驻车实验",cyan,17),-1,dp(40));
  status=label("",Color.WHITE,15);root.addView(status,-1,dp(54));
  stage=new FrameLayout(this);stage.setBackgroundColor(0xff101f2d);root.addView(stage,new LinearLayout.LayoutParams(-1,0,1));
  info=label("后视  03\n\n左侧  00     /     360° 俯视     /     右侧  01\n\n选择「样片」检查标定拼接\n选择「恢复」重新连接四路相机",0xffa5bdd2,16);
  stage.addView(info); setup();
  root.addView(label("仅限 P 挡静止测试 · 无轨迹和雷达 · 请勿用于驾驶",0xffffc388,13),-1,dp(35));
  LinearLayout bar=new LinearLayout(this);root.addView(bar,-1,dp(56));
  button(bar,"恢复",cyan,this::ask);button(bar,"样片",blue,()->start(false));button(bar,"诊断",blue,()->{stop("已停止");startActivity(new Intent(this,Main.class));});button(bar,"退出",0xffab3549,this::finish);
  stop("准备连接四路相机…");
 }
 LinearLayout root;
 FrameLayout hud;
 TextView direction,mode,mirror,clock;
 volatile int mainId=3;
 volatile boolean wheels=true;
 volatile int lens=1;
 volatile boolean guides=true,flip=true;
 TextView lineButton;
 final String[] lenses={"标准","广角","超广角"};
 String[] labels={"左视","右视","前视","后视"};
 TextView chip(String name,int gravity,int x,int y,int width,Runnable click){
  TextView v=label(name,Color.WHITE,14);
  android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();
  bg.setColor(0xcb102233);bg.setCornerRadius(dp(10));v.setBackground(bg);
  FrameLayout.LayoutParams l=new FrameLayout.LayoutParams(dp(width),dp(42),gravity);
  l.setMargins(dp(x),dp(y),dp(x),dp(y));hud.addView(v,l);
  if(click!=null)v.setOnClickListener(z->click.run());return v;
 }
 void setup(){
  hud=new FrameLayout(this);stage.addView(hud);
  chip("停止",51,8,8,58,()->stop("已停止")).setTextColor(0xffffaaa4);
  direction=chip("",49,0,8,92,()->{
   new AlertDialog.Builder(this).setTitle("切换上方主画面").setItems(labels,(d,i)->{mainId=i;refreshView();}).show();
  });
  mode=chip("",53,8,8,70,()->{lens=(lens+1)%3;refreshView();});
  mirror=chip("",53,8,56,88,()->{flip=!flip;refreshView();});
  chip("轮侧 / 平视",51,8,56,90,()->{wheels=!wheels;refreshView();});
  lineButton=chip("",49,0,56,94,()->{guides=!guides;refreshView();});
  clock=chip("",49,0,0,310,null);
  clock.getLayoutParams().height=dp(30);
  hud.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,orr,ob)->clock.setTranslationY((b-t)*.54f-clock.getHeight()-dp(5)));
  clock.setTextSize(12*scale());
  hud.setOnTouchListener((v,e)->{
   if(e.getAction()==MotionEvent.ACTION_UP && current!=null){
    float x=e.getX()/v.getWidth(),y=e.getY()/v.getHeight();
    if(y>.54f)mainId=x<.37?0:x>.63?1:3;
    else mainId=mainId==3?2:3;
    refreshView();
   }return true;
  });
 }
 void refreshView(){
  direction.setText(labels[mainId]+"  ▾");
  mode.setText(lenses[lens]);
  lineButton.setVisibility(mainId>=2?View.VISIBLE:View.GONE);
  lineButton.setText(guides?"静态线 开":"静态线 关");
  lineButton.setTextColor(guides?0xffffd83d:Color.WHITE);
  mirror.setVisibility(mainId==3?View.VISIBLE:View.GONE);
  mirror.setText(flip?"后视镜像":"后视原向");
  if(current!=null)current.view.requestRender();
 }
 void viewing(boolean on){
  for(int i=0;i<root.getChildCount();i++)if(root.getChildAt(i)!=stage)root.getChildAt(i).setVisibility(on?View.GONE:View.VISIBLE);
  root.setPadding(0,0,0,0);
  hud.setVisibility(on?View.VISIBLE:View.GONE);
  WindowInsetsController c=getWindow().getInsetsController();
  if(c!=null){
   c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
   if(on)c.hide(WindowInsets.Type.systemBars());else c.show(WindowInsets.Type.systemBars());
  }
 }
 public void onBackPressed(){if(current!=null)stop("已停止");else super.onBackPressed();}
 boolean resumed,waitingPermission,autoStart=true;
 protected void onResume(){
  super.onResume();
  resumed=true;
  if(autoStart&&!waitingPermission&&current==null)ask();
 }
 void ask(){
  if(!resumed||waitingPermission||current!=null)return;
  autoStart=false;
  if(checkSelfPermission("android.permission.CAMERA")!=0){
   waitingPermission=true;
   requestPermissions(new String[]{"android.permission.CAMERA"},9);
   return;
  }
  start(true);
 }
 public void onRequestPermissionsResult(int n,String[] p,int[] g){
  super.onRequestPermissionsResult(n,p,g);
  if(n!=9)return;
  waitingPermission=false;
  autoStart=g.length>0&&g[0]==0;
  if(!autoStart)status.setText("相机未授权，点恢复重试或查看样片");
  else if(resumed)ask();
 }
 protected void onPause(){
  resumed=false;
  if(current!=null&&current.live)autoStart=true;
  stop("已停止");
  super.onPause();
 }
 void stop(String why){
  Engine e=current;current=null;
  if(e!=null){e.dead=true;for(CameraDevice c:e.cams)if(c!=null)c.close();e.view.onPause();stage.removeView(e.view);e.release();}
  viewing(false);info.setVisibility(View.VISIBLE);status.setText(why);getWindow().clearFlags(128);
 }
 void start(boolean live){
  stop("正在准备投影…");
  if(live)try{
   CameraManager cm=getSystemService(CameraManager.class);
   for(int i=0;i<4;i++){
    String id=""+i;
    if(!Arrays.asList(cm.getCameraIdList()).contains(id)){status.setText("缺少 Camera ID "+i+"，请用诊断检查");return;}
    if(!Arrays.asList(cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(SurfaceTexture.class)).contains(new android.util.Size(1280,800))){
     status.setText("ID "+i+" 不支持 1280×800，已取消");return;}
   }
  }catch(Exception x){status.setText(x.toString());return;}
  current=new Engine(live);info.setVisibility(View.GONE);stage.addView(current.view,0);viewing(true);refreshView();getWindow().addFlags(128);current.tick();
 }
 static FloatBuffer buf(float... f){FloatBuffer b=ByteBuffer.allocateDirect(4*f.length).order(ByteOrder.nativeOrder()).asFloatBuffer();b.put(f);b.position(0);return b;}
 class Engine implements GLSurfaceView.Renderer {
  GLSurfaceView view=new GLSurfaceView(Surround.this);
  boolean live;volatile boolean dead;long begin=SystemClock.elapsedRealtime();
  CameraDevice[] cams=new CameraDevice[4];Surface[] surfaces=new Surface[4];SurfaceTexture[] st=new SurfaceTexture[4];
  AtomicBoolean[] dirty=new AtomicBoolean[4]; AtomicLongArray seen=new AtomicLongArray(4);
  AtomicIntegerArray counts=new AtomicIntegerArray(4);
  FloatBuffer[] mesh=new FloatBuffer[4];float[][] mat=new float[4][16];int[] tex=new int[4];
  FloatBuffer[] flat=new FloatBuffer[3];
  double[][] rot=new double[4][9];double[][] cal=new double[4][8];
  int key=-1,level;
  double[][] trans=new double[4][3];
  int paint;
  FloatBuffer[] marks=new FloatBuffer[2];
  // Only the front/rear virtual cameras change. Angles are nominal horizontal FOV.
  double extent(){return Math.tan(Math.toRadians(level==0?51:level==1?65:70));}
  double vertical(double aspect){
   return Math.min(1.42,(level==0?1.24:level==1?1.78:1.96)/Math.max(1,aspect));
  }
  double safeSpan(int id,double sy){return id==3&&level==2?Math.min(1.32,sy):sy;}
  double pitch(int id,double sy){
   return id==3?(level==0?.705:level==1?.89:.815-Math.toRadians(5))-Math.atan(sy):-.055;
  }
  double bend(){return level==0?0:level==1?.90:1.04;}
  double stretch(double x){return Math.sqrt(1+(level==0?0:.18)*x*x);}
  // Ground plane in factory calibration coordinates. Illustrative dimensions only.
  void point(FloatBuffer b,int id,boolean bird,boolean mirror,double lateral,double dist,double alpha){
   double x=2600+lateral,y=id==2?1640-dist:6310+dist;
   double u=(x+700)/6600,v=(y+500)/9000;
   if(!bird){
    double[] r=rot[id],t=trans[id];
    double X=r[0]*x+r[1]*y+t[0],Y=r[3]*x+r[4]*y+t[1],Z=r[6]*x+r[7]*y+t[2];
    double sy=vertical(w/(double)(height-Math.round(height*.46f)-2)),a=pitch(id,sy);sy=safeSpan(id,sy);
    double z=Z*Math.cos(a)+Y*Math.sin(a);
    double dx=X/z,dy=(Y*Math.cos(a)-Z*Math.sin(a))/z;
    double k=bend();
    double xn=k==0?dx/extent():Math.atan(dx*Math.tan(k)/extent())/k;
    u=.5+.5*(mirror?-xn:xn);
    v=.5+.5*dy/sy/stretch(dx);
   }
   double fade=bird?1:Math.min(1,Math.max(0,(4500-dist)/2600));
   b.put((float)u).put((float)v).put((float)(alpha*fade));
  }
  void strip(FloatBuffer b,int id,boolean bird,boolean mirror,double x1,double x2,double near,double far,double opacity){
   for(double d=near;d<far;d+=90){
    double e=Math.min(d+90,far);
    point(b,id,bird,mirror,x1,d,opacity);point(b,id,bird,mirror,x2,d,opacity);point(b,id,bird,mirror,x2,e,opacity);
    point(b,id,bird,mirror,x1,d,opacity);point(b,id,bird,mirror,x2,e,opacity);point(b,id,bird,mirror,x1,e,opacity);
   }
  }
  FloatBuffer lines(int id,boolean bird,boolean mirror){
   FloatBuffer b=ByteBuffer.allocateDirect(50000).order(ByteOrder.nativeOrder()).asFloatBuffer();
   for(int sign:new int[]{-1,1}){
    double near=bird?0:(id==2?490:440),far=bird?2200:4500;
    strip(b,id,bird,mirror,690*sign,910*sign,near,far,.32);
    for(int x:new int[]{690,910,1040}){
     double half=bird?19:x==1040?15:10;
     strip(b,id,bird,mirror,(x-half)*sign,(x+half)*sign,near,far,.93);
    }
    for(int d:new int[]{900,1600,2700})if(d<far)strip(b,id,bird,mirror,690*sign,800*sign,d,d+32,.98);
   }
   b.flip();return b;
  }
  void overlay(FloatBuffer b,int x,int y,int width,int high){
   glViewport(x,y,width,high);glUseProgram(paint);glEnable(GL_BLEND);
   glBlendFunc(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA);
   glVertexAttribPointer(0,3,GL_FLOAT,false,0,b);glDrawArrays(GL_TRIANGLES,0,b.limit()/3);
   glDisable(GL_BLEND);glUseProgram(program);
  }
  // Virtual pinhole, using the measured fisheye polynomial.
  FloatBuffer rectified(int id,int width,int high,boolean wheel,boolean broad,boolean mirrored){
   double[] c=cal[id];
   int nx=80,ny=60;
   float[][] grid=new float[(nx+1)*(ny+1)][4];
   double ratio=(double)width/high;
   double span=(broad?1.64:1.24)/Math.max(1,ratio);
   double tilt=id==3?(broad?.795:.705)-Math.atan(span):id==2?-.055:-.05;
   if(id>=2){span=vertical(ratio);tilt=pitch(id,span);span=safeSpan(id,span);}
   double sx=extent(),k=bend();
   double ct=Math.cos(tilt),st=Math.sin(tilt);
   for(int y=0;y<=ny;y++)for(int x=0;x<=nx;x++){
    double u=(double)x/nx,v=(double)y/ny;
    double X=(2*u-1)*span*ratio*(mirrored?-1:1),Y=(2*v-1)*span;
    if(id>=2){
     X=sx*(mirrored?-1:1)*(k==0?2*u-1:Math.tan(k*(2*u-1))/Math.tan(k));
     Y*=stretch(X);
    }
    double Z=ct-Y*st;Y=ct*Y+st;
    if(wheel){
     // World axes: x to vehicle right, y toward rear, z down.
     double sign=id==0?-1:1, yaw=sign*.245, down=.82;
     double dx=(2*u-1)*(broad?1.14:1.0)*Math.min(1,ratio);
     double dy=(2*v-1)*(broad?1.14:1.0)/Math.max(1,ratio);
     double along=Math.cos(down)-dy*Math.sin(down);
     double wx=dx*Math.cos(yaw)+along*Math.sin(yaw);
     double wy=along*Math.cos(yaw)-dx*Math.sin(yaw);
     double wz=Math.sin(down)+dy*Math.cos(down);
     double[] R=rot[id];
     X=R[0]*wx+R[1]*wy+R[2]*wz;
     Y=R[3]*wx+R[4]*wy+R[5]*wz;
     Z=R[6]*wx+R[7]*wy+R[8]*wz;
    }
    double r=Math.hypot(X,Y)+1e-12,t=Math.atan2(r,Z),a=t*t;
    double f=t*(1+a*(c[4]+a*(c[5]+a*(c[6]+a*c[7]))))/r;
    float[] pt=grid[y*(nx+1)+x];
    pt[0]=(float)u;pt[1]=(float)v;pt[2]=(float)((c[2]+.5+c[0]*X*f)/1280);pt[3]=(float)((c[3]+.5+c[1]*Y*f)/800);
   }
   FloatBuffer out=ByteBuffer.allocateDirect(nx*ny*96).order(ByteOrder.nativeOrder()).asFloatBuffer();
   for(int y=0;y<ny;y++)for(int x=0;x<nx;x++){
    int i=y*(nx+1)+x,j=i+nx+1;
    out.put(grid[i]).put(grid[j]).put(grid[i+1]).put(grid[j]).put(grid[j+1]).put(grid[i+1]);
   }
   out.position(0);return out;
  }
  int program,w,height,transform;boolean initialized;
  Engine(boolean l){live=l;view.setEGLContextClientVersion(2);view.setRenderer(this);view.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);}
  void fail(String why){h.post(()->{if(current==this)stop(why);});}
  void release(){for(int i=0;i<4;i++){if(surfaces[i]!=null)surfaces[i].release();if(st[i]!=null)st[i].release();}}
  void tick(){
   if(current!=this)return;
   long now=SystemClock.elapsedRealtime(),elapsed=now-begin;

   String fps="";boolean ready=true;
   for(int i=0;i<4;i++){
    long t=seen.get(i);
    if(t==0)ready=false;
    if((t==0&&elapsed>9000)||(live&&t>0&&now-t>1800)){stop("ID "+i+" 无帧或断流，已停止全部预览");return;}
    fps+="  "+counts.getAndSet(i,0);
   }
   clock.setText((live?"实时预览":"离线样片")+"  ·  "+(!ready?"正在连接…":live?"FPS"+fps+" · 未校准勿驾驶":"非实时  ·  静态参考未校准"));
   h.postDelayed(this::tick,1000);
  }
  void open(int i){
   if(dead||i>=4)return;
   try{
    getSystemService(CameraManager.class).openCamera(""+i,new CameraDevice.StateCallback(){
     public void onError(CameraDevice c,int n){c.close();fail("ID "+i+" 打开失败  "+n);}
     public void onDisconnected(CameraDevice c){c.close();fail("ID "+i+" 断开");}
     public void onOpened(CameraDevice c){
      if(dead){c.close();return;}cams[i]=c;
      try{c.createCaptureSession(Collections.singletonList(surfaces[i]),new CameraCaptureSession.StateCallback(){
       public void onConfigureFailed(CameraCaptureSession s){fail("ID "+i+" 配置失败");}
       public void onConfigured(CameraCaptureSession s){
        if(dead){s.close();return;}
        try{CaptureRequest.Builder b=c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);b.addTarget(surfaces[i]);s.setRepeatingRequest(b.build(),null,h);open(i+1);}
        catch(Exception x){fail("ID "+i+" "+x);}
       }
      },h);}catch(Exception x){fail(x.toString());}
     }
    },h);
   }catch(Exception x){fail(x.toString());}
  }
  int shader(int type,String src){
   int n=glCreateShader(type);glShaderSource(n,src);glCompileShader(n);int[] ok={0};glGetShaderiv(n,GL_COMPILE_STATUS,ok,0);if(ok[0]==0)throw new RuntimeException(glGetShaderInfoLog(n));return n;
  }
  public void onSurfaceCreated(GL10 unused,EGLConfig cfg){
   try{
    if(initialized){fail("图形环境已重置，请重新开始");return;}initialized=true;
    program=glCreateProgram();
    glAttachShader(program,shader(GL_VERTEX_SHADER,"attribute vec4 a; varying vec2 uv; void main(){gl_Position=vec4(a.x*2.-1.,1.-a.y*2.,0.,1.);uv=a.zw;}"));
    glAttachShader(program,shader(GL_FRAGMENT_SHADER,"#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES cam; uniform mat4 m; varying vec2 uv; void main(){if(uv.x<0.||uv.y<0.||uv.x>1.||uv.y>1.)discard;gl_FragColor=texture2D(cam,(m*vec4(uv.x,1.-uv.y,0.,1.)).xy);}"));
    glBindAttribLocation(program,0,"a");glLinkProgram(program);int[] ok={0};glGetProgramiv(program,GL_LINK_STATUS,ok,0);if(ok[0]==0)throw new RuntimeException(glGetProgramInfoLog(program));
    paint=glCreateProgram();
    glAttachShader(paint,shader(GL_VERTEX_SHADER,"attribute vec3 pt; varying lowp float opacity; void main(){gl_Position=vec4(pt.x*2.-1.,1.-pt.y*2.,0.,1.); opacity=pt.z;}"));
    glAttachShader(paint,shader(GL_FRAGMENT_SHADER,"precision mediump float; varying lowp float opacity; void main(){gl_FragColor=vec4(1.,.82,.025,opacity);}"));
    glBindAttribLocation(paint,0,"pt");glLinkProgram(paint);glGetProgramiv(paint,GL_LINK_STATUS,ok,0);if(ok[0]==0)throw new RuntimeException(glGetProgramInfoLog(paint));
    glUseProgram(program);transform=glGetUniformLocation(program,"m");glEnableVertexAttribArray(0);
    try(InputStream src=getAssets().open("params.json")){
     java.util.Scanner sc=new java.util.Scanner(src,"UTF-8").useDelimiter("\\A");
     org.json.JSONArray list=new org.json.JSONArray(sc.next());
     for(int i=0;i<4;i++)for(int j=0;j<3;j++)trans[i][j]=list.getJSONObject(i).getJSONArray("tvec").getDouble(j);
     for(int i=0;i<4;i++)for(int j=0;j<9;j++)rot[i][j]=list.getJSONObject(i).getJSONArray("rotation").getDouble(j);
     for(int i=0;i<4;i++)for(int j=0;j<8;j++)cal[i][j]=list.getJSONObject(i).getJSONArray(j<4?"fx_fy_cx_cy":"k").getDouble(j%4);
    }
    glGenTextures(4,tex,0);
    for(int k=0;k<4;k++){
     final int i=k;
     try(InputStream in=getAssets().open(names[i]+".mesh")){
      byte[] data=new byte[64*128*6*16];new DataInputStream(in).readFully(data);
      ByteBuffer b=ByteBuffer.allocateDirect(data.length).order(ByteOrder.LITTLE_ENDIAN);b.put(data);b.position(0);mesh[i]=b.asFloatBuffer();
     }
     int t=GL_TEXTURE_EXTERNAL_OES;glBindTexture(t,tex[i]);glTexParameteri(t,GL_TEXTURE_MIN_FILTER,GL_LINEAR);glTexParameteri(t,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
     glTexParameteri(t,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTexParameteri(t,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
     dirty[i]=new AtomicBoolean();st[i]=new SurfaceTexture(tex[i]);st[i].setDefaultBufferSize(1280,800);
     st[i].setOnFrameAvailableListener(s->{if(!dead){dirty[i].set(true);view.requestRender();}},h);
     surfaces[i]=new Surface(st[i]);
     if(!live)try(InputStream file=getAssets().open(names[i]+".jpg")){
      Bitmap bmp=BitmapFactory.decodeStream(file);Canvas c=surfaces[i].lockCanvas(null);c.drawBitmap(bmp,null,new Rect(0,0,1280,800),null);surfaces[i].unlockCanvasAndPost(c);bmp.recycle();
     }
    }
    if(live)h.post(()->open(0));
   }catch(Exception x){fail(x.toString());}
  }
  public void onSurfaceChanged(GL10 g,int x,int y){w=x;height=y;key=-1;}
  void draw(int i,FloatBuffer b,int x,int y,int width,int high){
   glViewport(x,y,width,high);glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex[i]);glUniformMatrix4fv(transform,1,false,mat[i],0);
   glVertexAttribPointer(0,4,GL_FLOAT,false,0,b);glDrawArrays(GL_TRIANGLES,0,b.capacity()/4);
  }
  public void onDrawFrame(GL10 g){
   glClearColor(.035f,.07f,.11f,1);glClear(GL_COLOR_BUFFER_BIT);
   if(dead||surfaces[3]==null)return;
   try{
    boolean all=true;
    for(int i=0;i<4;i++){
     if(dirty[i].getAndSet(false)){
      st[i].updateTexImage();st[i].getTransformMatrix(mat[i]);seen.set(i,SystemClock.elapsedRealtime());counts.incrementAndGet(i);
     }
     if(seen.get(i)==0)all=false;
    }
    if(!all)return;
    int lower=Math.round(height*.46f),upper=height-lower-2;
    int side=Math.round(w*.37f),mid=w-2*side;
    int id=mainId;level=lens;boolean broad=level!=0,rev=flip,show=guides&&id>=2;
    boolean wh=wheels;int next=(wh?16:0)+id+(level*32)+(rev?8:0);
    if(key!=next){
     flat[0]=rectified(0,side,lower,wh,true,false);
     flat[1]=rectified(1,side,lower,wh,true,false);
     flat[2]=rectified(id,w,upper,false,broad,id==3&&rev);
     if(id>=2){marks[0]=lines(id,false,id==3&&rev);marks[1]=lines(id,true,false);}
     key=next;
    }
    draw(id,flat[2],0,lower+2,w,upper);
    if(show)overlay(marks[0],0,lower+2,w,upper);
    draw(0,flat[0],0,0,side-1,lower);
    draw(1,flat[1],w-side+1,0,side-1,lower);
    int mw=Math.max(mid,(lower*11+14)/15),mh=Math.max(lower,(mid*15+10)/11);
    glEnable(GL_SCISSOR_TEST);glScissor(side+1,0,mid-2,lower);
    for(int i=0;i<4;i++)draw(i,mesh[i],(w-mw)/2,(lower-mh)/2,mw,mh);
    if(show)overlay(marks[1],(w-mw)/2,(lower-mh)/2,mw,mh);
    glDisable(GL_SCISSOR_TEST);
    if(glGetError()!=GL_NO_ERROR)fail("GPU 绘制失败");
   }catch(Exception ex){fail(ex.toString());}
  }
 }
}
