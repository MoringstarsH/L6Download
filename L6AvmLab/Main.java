package cn.l6.avmlab;
import android.app.*;
import android.os.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;
import android.hardware.camera2.*;
import android.util.Size;
import java.util.*;
import java.io.*;

public class Main extends Activity {
 final int bg=0xff09131f,card=0xff152739,mint=0xff53ead2,white=0xffedf6ff,sub=0xffafc5d8;
 Handler h=new Handler(Looper.getMainLooper());
 CameraManager manager;
 String[] ids={};
 String[] labels={"主画面","左侧","俯视候选","右侧"};
 Slot[] slots=new Slot[4];
 TextView status,stop;
 int epoch=0; boolean active=false;long end;
 int target=39;
 int dp(int x){return Math.round(getResources().getDisplayMetrics().density*x);}
 GradientDrawable box(int color){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(10));return d;}
 TextView text(String s,int size,int color){
  TextView v=new TextView(this);v.setText(s);v.setTextSize(size);v.setTextColor(color);v.setGravity(Gravity.CENTER_VERTICAL);v.setPadding(dp(6),0,dp(6),0);return v;
 }
 LinearLayout row(){return new LinearLayout(this);}
 void add(LinearLayout l,View v,int height,float weight){
  LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(l.getOrientation()==1?-1:0,height<0?height:dp(height),weight);
  p.setMargins(dp(3),dp(3),dp(3),dp(3));l.addView(v,p);
 }
 TextView btn(LinearLayout l,String name,int c,Runnable r){
  TextView b=text(name,14,c==mint?bg:white);b.setGravity(17);b.setBackground(box(c));b.setOnClickListener(v->r.run());add(l,b,-1,1);return b;
 }
 void msg(String s){status.setText(s);}
 public void onCreate(Bundle b){
  super.onCreate(b);getWindow().setStatusBarColor(bg);
  manager=getSystemService(CameraManager.class);
  LinearLayout root=row();root.setOrientation(1);root.setBackgroundColor(bg);root.setPadding(dp(7),dp(5),dp(7),dp(6));setContentView(root);
  LinearLayout top=row();add(root,top,48,0);add(top,text("L6 AVM LAB",15,mint),-1,1.35f);
  btn(top,"原厂全景",card,this::stock);btn(top,"39 / 40",card,this::modes);
  status=text("",13,sub);add(root,status,-2,0);status.setMinHeight(dp(42));status.setMaxLines(3);
  for(int i=0;i<4;i++)slots[i]=new Slot(i);
  add(root,slots[0].panel,0,1.52f);
  LinearLayout low=row();add(root,low,0,1);
  for(int i=1;i<4;i++)add(low,slots[i].panel,-1,1);
  add(root,text("仅限驻车 P 挡  ·  点画面选 ID  ·  不用于驾驶",13,sub),30,0);
  LinearLayout controls=row();add(root,controls,54,0);
  btn(controls,"单路",card,()->test(0));btn(controls,"左右",card,()->test(1,3));btn(controls,"四路",card,()->test(0,1,2,3));
  stop=btn(controls,"停止",0xffac3548,()->halt("已停止，摄像头已释放"));
  refresh();
 }
 void refresh(){
  try{
   ids=manager.getCameraIdList();List<String> all=Arrays.asList(ids);
   if(all.contains("0"))slots[1].pick("0");if(all.contains("1"))slots[3].pick("1");
   msg("发现 "+ids.length+" 个 Camera ID  ·  主画面和俯视需手动选择\n左 0 / 右 1 为补盲案例默认值，方向待确认");
  }catch(Exception e){msg(e.toString());}
 }
 void stock(){
  halt("已停止预览");
  try{startActivity(new Intent(Intent.ACTION_MAIN).setClassName("com.ecarx.parking","com.ecarx.parking.MainAvmActivity"));}
  catch(Exception e){msg("未找到可用的原厂全景入口");}
 }
 void modes(){
  halt("日志识别不控制原厂视角");
  new AlertDialog.Builder(this).setTitle("选择核对目标 · 不切换视角")
   .setItems(new String[]{"39   /   导入 QNX 文本日志","40   /   导入 QNX 文本日志"},(d,i)->{
    target=39+i;
    try{startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),7);}
    catch(Exception e){msg("系统没有文件选择器");}
   }).show();
 }
 public void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);b.putInt("target",target);}
 public void onRestoreInstanceState(Bundle b){super.onRestoreInstanceState(b);target=b.getInt("target",39);}
 protected void onActivityResult(int req,int res,Intent data){
  super.onActivityResult(req,res,data);if(req!=7||res!=RESULT_OK||data==null)return;
  int t=target;msg("正在核对模式 "+t);
  new Thread(()->{try(BufferedReader r=new BufferedReader(new InputStreamReader(getContentResolver().openInputStream(data.getData())))){
   String result=Modes.scan(r,t);h.post(()->{if(!active)msg(result);});
  }catch(Exception e){h.post(()->msg("读取失败，请选择解压后的文本日志"));}}).start();
 }
 void halt(String why){
  epoch++;active=false;getWindow().clearFlags(128);
  for(Slot s:slots)s.close();stop.setText("停止");msg(why);
 }
 protected void onPause(){if(active)halt("已离开预览，自动停止");super.onPause();}
 public void onRequestPermissionsResult(int n,String[] p,int[] g){
  super.onRequestPermissionsResult(n,p,g);msg(checkSelfPermission(android.Manifest.permission.CAMERA)==0?"相机已授权，请再次选择测试":"无相机权限，未启动");
 }
 void tick(int e){
  if(epoch!=e)return;long left=end-SystemClock.elapsedRealtime();
  if(left<=0){halt("30 秒测试结束");return;}
  stop.setText("停止 "+((left+999)/1000)+"s");
  for(Slot s:slots)if(s.cam!=null)s.update();
  h.postDelayed(()->tick(e),500);
 }
 void test(int... indexes){
  halt("准备预览");
  if(checkSelfPermission(android.Manifest.permission.CAMERA)!=0){requestPermissions(new String[]{android.Manifest.permission.CAMERA},1);return;}
  Set<String> set=new HashSet<>();
  for(int i:indexes){
   Slot s=slots[i];if(s.id==null){msg("请点「"+labels[i]+"」选择 Camera ID");return;}
   if(!set.add(s.id)){msg("请选择不同的 Camera ID");return;}
   if(!s.tv.isAvailable()){msg("预览区未就绪");return;}
  }
  String info="单路";
  if(set.size()>1){
   info="系统未声明此组合支持并发，可能失败";
   try{for(Set<String> group:manager.getConcurrentCameraIds())if(group.containsAll(set))info="系统声明支持此并发组合";}catch(Exception ignored){}
  }
  new AlertDialog.Builder(this).setTitle("停车测试  /  ID "+set)
   .setMessage(info+"\n请确认车辆停稳、P 挡，已退出原厂全景和补盲。测试可能占用摄像头，勿挂挡。30 秒自动停止。")
   .setNegativeButton("取消",null).setPositiveButton("已停稳，开始",(d,w)->{
    active=true;int e=++epoch;end=SystemClock.elapsedRealtime()+30000;getWindow().addFlags(128);
    msg("原始预览 · 未校正方向与畸变 · 非拼接画面\n无帧或断流将停止全部预览");
    for(int i:indexes){if(epoch==e)slots[i].open(e);}
    tick(e);
   }).show();
 }
 class Slot implements TextureView.SurfaceTextureListener{
  int i,frames;long last,start;String id;Size size;
  FrameLayout panel=new FrameLayout(Main.this);TextureView tv=new TextureView(Main.this);
  TextView title,stats,blank;CameraDevice cam;Surface surface;
  Slot(int index){
   i=index;panel.setBackground(box(card));panel.setClipToOutline(true);
   panel.addView(tv);tv.setSurfaceTextureListener(this);
   blank=text("＋",25,sub);blank.setGravity(17);blank.setBackgroundColor(card);panel.addView(blank);
   title=text(labels[i]+" ▾",14,mint);stats=text("",12,white);
   title.setBackgroundColor(0xbb0b1926);stats.setBackgroundColor(0xbb0b1926);
   panel.addView(title,new FrameLayout.LayoutParams(-1,dp(34),48));
   panel.addView(stats,new FrameLayout.LayoutParams(-1,dp(40),80));
   panel.setOnClickListener(v->{halt("选好 ID 后点击下方测试");if(ids.length==0){refresh();return;}
    new AlertDialog.Builder(Main.this).setTitle(labels[i]+" · Camera ID").setItems(ids,(d,k)->pick(ids[k])).show();});
  }
  void pick(String x){id=x;title.setText(labels[i]+" ▾");blank.setText("ID "+x);blank.setTextSize(17);stats.setText("待测试");}
  void close(){
   if(cam!=null)cam.close();cam=null;if(surface!=null)surface.release();surface=null;
   blank.setVisibility(View.VISIBLE);if(id!=null){blank.setText("ID "+id);stats.setText("已停止");}
  }
  void fail(int e,String reason){if(epoch==e)halt("ID "+id+" · "+reason);}
  void open(int e){
   try{
    Size[] sizes=manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(SurfaceTexture.class);
    size=Collections.min(Arrays.asList(sizes),Comparator.comparingInt(s->Math.abs(s.getWidth()-1280)+Math.abs(s.getHeight()-800)));
    SurfaceTexture st=tv.getSurfaceTexture();st.setDefaultBufferSize(size.getWidth(),size.getHeight());fit();
    surface=new Surface(st);frames=0;last=start=SystemClock.elapsedRealtime();blank.setText("连接中");
    h.postDelayed(()->watch(e),4500);
    manager.openCamera(id,new CameraDevice.StateCallback(){
     public void onDisconnected(CameraDevice c){c.close();fail(e,"连接断开");}
     public void onError(CameraDevice c,int n){c.close();fail(e,n==2?"并发数量超限":n==1?"摄像头被占用":"相机错误 "+n);}
     public void onOpened(CameraDevice c){
      if(epoch!=e){c.close();return;}cam=c;
      try{c.createCaptureSession(Collections.singletonList(surface),new CameraCaptureSession.StateCallback(){
       public void onConfigureFailed(CameraCaptureSession s){fail(e,"流配置失败");}
       public void onConfigured(CameraCaptureSession s){
        if(epoch!=e){s.close();return;}
        try{CaptureRequest.Builder b=c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);b.addTarget(surface);s.setRepeatingRequest(b.build(),null,h);}
        catch(Exception ex){fail(e,ex.toString());}
       }
      },h);}catch(Exception ex){fail(e,ex.toString());}
     }
    },h);
   }catch(Exception ex){fail(e,ex.toString());}
  }
  void watch(int e){if(epoch!=e)return;if(SystemClock.elapsedRealtime()-last>1800)fail(e,"未收到连续画面");else h.postDelayed(()->watch(e),500);}
  void fit(){if(size==null)return;float r=(float)size.getWidth()*tv.getHeight()/size.getHeight()/tv.getWidth();
   Matrix m=new Matrix();m.setScale(Math.min(1,r),Math.min(1,1/r),tv.getWidth()/2f,tv.getHeight()/2f);tv.setTransform(m);}
  void update(){long now=SystemClock.elapsedRealtime();if(now-start>=1000){stats.setText("ID "+id+" · "+Math.round(frames*1000f/(now-start))+" fps\n"+size);frames=0;start=now;}}
  public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){}
  public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){fit();}
  public boolean onSurfaceTextureDestroyed(SurfaceTexture t){if(active)halt("预览已结束");return true;}
  public void onSurfaceTextureUpdated(SurfaceTexture t){if(cam!=null){blank.setVisibility(View.GONE);frames++;last=SystemClock.elapsedRealtime();}}
 }
}

