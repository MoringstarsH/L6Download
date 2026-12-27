package cn.l6.avmlab;
import java.io.*;
import java.util.regex.*;
public class Modes {
 public static String scan(BufferedReader r,int target)throws IOException{
  Pattern p=Pattern.compile("setAVMViewMode\\s+viewtype\\s*=\\s*\\d+,\\s*viewmode\\s*=\\s*(\\d+)");
  int count=0,last=-1;String hit="";
  for(String s;(s=r.readLine())!=null;){
   Matcher m=p.matcher(s);
   if(m.find()){
    last=Integer.parseInt(m.group(1));
    if(last==target){count++;hit=s.matches("^\\d{4}-.*")?s.substring(0,23):"";}
   }
  }
  return last<0?"未找到虹软视角记录":"目标 "+target+" · 命中 "+count+" 次  "+hit+"\n文件末次模式 "+last+"（非实时）";
 }
}
