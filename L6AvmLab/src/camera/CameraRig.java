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

final class CameraRig {
  final CameraManager manager;
  final Handler h;
  final Surface[] surfaces;
  final CameraDevice[] cams=new CameraDevice[4];
  final java.util.function.Consumer<String> failure;
  boolean dead;
  CameraRig(Context context, Handler handler, Surface[] output, java.util.function.Consumer<String> onError){
    manager=context.getSystemService(CameraManager.class);
    h=handler; surfaces=output; failure=onError;
  }
  static boolean available(Context context){
    try {
      CameraManager cm=context.getSystemService(CameraManager.class);
      List<String> ids=Arrays.asList(cm.getCameraIdList());
      for(int i=0;i<4;i++){
        if(!ids.contains(""+i))return false;
        android.util.Size[] sizes=cm.getCameraCharacteristics(""+i)
          .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(SurfaceTexture.class);
        if(!Arrays.asList(sizes).contains(new android.util.Size(1280,800)))return false;
      }
      return true;
    }catch(Exception e){return false;}
  }
  void close(){
    dead=true;
    for(CameraDevice c:cams)if(c!=null)c.close();
  }
  void fail(String reason){if(!dead)failure.accept(reason);}
  void open(int i){
   if(dead||i>=4)return;
   try{
    manager.openCamera(""+i,new CameraDevice.StateCallback(){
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
}
