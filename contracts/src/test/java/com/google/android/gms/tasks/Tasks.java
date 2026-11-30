package com.google.android.gms.tasks;
import java.util.*;import java.util.concurrent.*;
public final class Tasks {
 public static final List<Long> timeouts=Collections.synchronizedList(new ArrayList<Long>());
 public static <T> T await(Task<T> task,long timeout,TimeUnit unit)throws ExecutionException,InterruptedException,TimeoutException {
  if(unit!=TimeUnit.SECONDS)throw new AssertionError("timeout unit");timeouts.add(timeout);
  try{return task.await();}catch(ExecutionException e){throw e;}catch(InterruptedException e){throw e;}catch(TimeoutException e){throw e;}catch(Exception e){throw new ExecutionException(e);}
 }
}