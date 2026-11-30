package com.plasticbuild.ripple;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Serial screenshot callbacks, with no worker retained between idle sessions. */
public final class ScreenshotWork {
 private ScreenshotWork(){}
 public static ExecutorService create(){
  // Do not shut this down when the service is destroyed: Android can deliver an
  // already-requested screenshot later. Its callback still needs to free buffers.
  // Zero core workers release the thread after 15 seconds without callbacks.
  return new ThreadPoolExecutor(0,1,15,TimeUnit.SECONDS,
    new LinkedBlockingQueue<Runnable>(),r->new Thread(r,"circle-screenshot"));
 }
}
