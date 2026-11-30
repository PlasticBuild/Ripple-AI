package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import com.google.android.gms.tasks.TaskCompletionSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE)
public class CopyOcrCompatibilityTest {
 @Test public void pdfReaderOwnershipWaitsForActualSdkCompletionAfterInterrupt()throws Exception{
  TaskCompletionSource<String> task=new TaskCompletionSource<>();
  CountDownLatch waiting=new CountDownLatch(1),returned=new CountDownLatch(1);
  java.util.concurrent.atomic.AtomicBoolean restoredInterrupt=new java.util.concurrent.atomic.AtomicBoolean();
  Thread owner=new Thread(()->{
   Thread.currentThread().interrupt();waiting.countDown();CopyOcr.finishReader(task.getTask());
   restoredInterrupt.set(Thread.currentThread().isInterrupted());returned.countDown();
  });
  owner.setDaemon(true);owner.start();
  try{
   assertTrue(waiting.await(2,TimeUnit.SECONDS));
   assertFalse("Await interruption must not release a bitmap still used by MLKit",returned.await(50,TimeUnit.MILLISECONDS));
   task.setResult("complete");assertTrue(returned.await(2,TimeUnit.SECONDS));assertTrue(restoredInterrupt.get());
  }finally{if(!task.getTask().isComplete())task.setResult("cleanup");owner.join(2000);}
 }
 @Test public void neighboringAndDistantColumnsKeepTheirOwnWordBounds(){
  CopyOcr.Candidate left=new CopyOcr.Candidate("word",new Rect(12,30,55,50),.95f,0);
  CopyOcr.Candidate neighbor=new CopyOcr.Candidate("next",new Rect(56,30,100,50),.94f,0);
  CopyOcr.Candidate right=new CopyOcr.Candidate("word",new Rect(500,30,550,50),.93f,0);
  List<CopyOcr.Candidate> result=CopyOcr.merge(new ArrayList<>(Arrays.asList(right,neighbor,left)));
  assertEquals(3,result.size());assertSame(left,result.get(0));assertSame(neighbor,result.get(1));assertSame(right,result.get(2));
  assertEquals(new Rect(12,30,55,50),left.box);assertEquals(new Rect(500,30,550,50),right.box);
 }
 @Test public void conflictingReadersRetainHighestQualityOriginalWordAndBox(){
  CopyOcr.Candidate turkish=new CopyOcr.Candidate("sakalı",new Rect(20,40,85,60),.98f,0);
  CopyOcr.Candidate competing=new CopyOcr.Candidate("sakali",new Rect(22,40,84,60),.70f,1);
  List<CopyOcr.Candidate> result=CopyOcr.merge(new ArrayList<>(Arrays.asList(competing,turkish)));
  assertEquals(1,result.size());assertSame(turkish,result.get(0));assertEquals("sakalı",result.get(0).text);
  assertEquals(new Rect(20,40,85,60),result.get(0).box);
 }
 @Test public void equalConfidenceUsesOriginalReaderPriorityAndSeparateRowsSurvive(){
  CopyOcr.Candidate latin=new CopyOcr.Candidate("test",new Rect(20,20,70,40),.90f,0);
  CopyOcr.Candidate alternate=new CopyOcr.Candidate("test",new Rect(20,20,70,40),.90f,1);
  CopyOcr.Candidate secondRow=new CopyOcr.Candidate("test",new Rect(20,60,70,80),.90f,0);
  List<CopyOcr.Candidate> result=CopyOcr.merge(new ArrayList<>(Arrays.asList(alternate,secondRow,latin)));
  assertEquals(2,result.size());assertSame(latin,result.get(0));assertSame(secondRow,result.get(1));
 }
}
