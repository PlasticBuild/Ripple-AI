package com.google.android.gms.tasks;
import java.util.concurrent.*;
public class Task<T> {
 public volatile boolean complete; public volatile T value; public volatile Exception error;
 public boolean timeout,blocked; public volatile int waits; public Runnable onComplete;
 public synchronized boolean isComplete(){return complete;}
 public synchronized void finish(){if(!complete){complete=true;if(onComplete!=null)onComplete.run();notifyAll();}}
 public synchronized void fail(Exception e){error=e;finish();}
 public synchronized T await() throws Exception {
  waits++;notifyAll();
  if(timeout&&!complete)throw new TimeoutException("fixture timeout");
  if(!blocked&&!complete)finish();
  while(!complete)wait();
  if(error!=null)throw new ExecutionException(error);return value;
 }
 public static <T> Task<T> result(T value){Task<T> t=new Task<T>();t.value=value;t.complete=true;return t;}
}