package com.plasticbuild.ripple;

import android.content.Context;
import java.io.*;
import java.security.MessageDigest;

/** Verified, private copies of the bundled OCR models. No network is used. */
public final class OcrModels {
 static final String[] NAMES={"Arabic","Cyrillic","ben","ell","guj","heb","kat","kan","tam","tel","tha","eng"};
 // Pinned sizes and hashes match the bundled model manifest.
 private static final long[] SIZES={9311038L,29252466L,855841L,1419514L,1418394L,961404L,2524769L,3608331L,3237963L,2769654L,1072600L,4113088L};
 private static final String[] HASHES={"47c262ac4e843c024df87ffa1363b77a821a843c069c71ef7650f4d2ecfea1e8","a80325ebb1c7aa2dca5002ec05b15052a51dcb2e9e65373c264a3df7ac284358","31163084c279aaebd376216f0c3d5c17ad4b5fee8db49dae79c20000b5de5964","4fba8a0b461038d51f1c20d043d4f2ac38c4e778f1b90830847f7bd8fa3ba726","fa69658614b4946a9afae8853d67e0689838803dfa3d12c2e35ec53ee6f8df34","11f9e43ab227f786352a50f75c94c2e9906f1baba86d93276da19da7ce0904db","557abb6f1c68bc1b286f1bdd00bb6b82f85a427a91899807dab6c2f6c7986731","bd31e6b6ae93271e3bcf5383d306d8eefbb91542937cd6d735a5930c970e61d8","d02fbec24be4b07e32e80d0ccfc3b6b67a3c5d61c9d0a7c8532677990912c6ec","d10691fddd5b67802e1c12800ebb321d3b8bcd8d24a2ac3ff206f93188c04ab5","294227cc2d1292b0acb28d61d4115c88252b96d466ca90b417cf4cf0c67bf07c","7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2"};
 private static volatile File verified;
 private static final Object installLock=new Object();
 private static boolean warming;
 private OcrModels(){}

 public static synchronized void warm(Context caller){
  if(caller==null || verified!=null || warming)return;
  Context app=caller.getApplicationContext();if(app==null)return;
  warming=true;
  Thread worker=new Thread(()->{
   try{install(app);}catch(Exception e){android.util.Log.w("CircleOCR","OCR setup will retry on the next scan",e);}
   finally{synchronized(OcrModels.class){warming=false;}}
  },"circle-ocr-model-setup");
  worker.setPriority(Thread.MIN_PRIORITY);worker.start();
 }

 static File install(Context app)throws Exception{
  synchronized(installLock){
  if(verified!=null)return verified;
  File root=new File(app.getFilesDir(),"circle_ocr_v25");
  File data=new File(root,"tessdata");
  if(!data.isDirectory() && !data.mkdirs())throw new IOException("Cannot create offline OCR storage");
  for(int i=0;i<NAMES.length;i++){
   interrupted();File target=new File(data,NAMES[i]+".traineddata");
   if(valid(target,i))continue;
   File temporary=new File(data,NAMES[i]+".tmp");
   try{
    String asset=i==NAMES.length-1?"tessdata/eng.traineddata":"circle-ocr-v25/"+NAMES[i]+".traineddata";
    MessageDigest hash=MessageDigest.getInstance("SHA-256");long bytes=0;
    try(InputStream input=app.getAssets().open(asset);FileOutputStream output=new FileOutputStream(temporary)){
     byte[] buffer=new byte[65536];int count;
     while((count=input.read(buffer))!=-1){interrupted();output.write(buffer,0,count);hash.update(buffer,0,count);bytes+=count;}
     output.getFD().sync();
    }
    if(bytes!=SIZES[i] || temporary.length()!=SIZES[i] || !matches(hash,i))throw new IOException("Bundled OCR model failed verification: "+NAMES[i]);
    java.nio.file.Files.move(temporary.toPath(),target.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
   }finally{if(temporary.exists())temporary.delete();}
  }
  verified=root;return root;
  }
 }

 private static boolean valid(File file,int index)throws Exception{
  if(!file.isFile() || file.length()!=SIZES[index])return false;
  MessageDigest hash=MessageDigest.getInstance("SHA-256");
  try(InputStream input=new FileInputStream(file)){
   byte[] buffer=new byte[65536];int count;
   while((count=input.read(buffer))!=-1){interrupted();hash.update(buffer,0,count);}
  }
  return matches(hash,index);
 }
 private static boolean matches(MessageDigest hash,int index){
  byte[] digest=hash.digest();String expected=HASHES[index];
  for(int i=0;i<digest.length;i++){
   int value=digest[i]&255;
   if(Character.digit(expected.charAt(i*2),16)!=(value>>>4) || Character.digit(expected.charAt(i*2+1),16)!=(value&15))return false;
  }
  return true;
 }
 static void interrupted()throws InterruptedException{if(Thread.currentThread().isInterrupted())throw new InterruptedException();}
}
