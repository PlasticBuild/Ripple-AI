package com.plasticbuild.ripple;
import android.content.Context;
public final class TranslationEngine { public static volatile Context initialized;public static volatile int initializations;public static volatile java.util.concurrent.CountDownLatch gate;public static void initialize(Context c){initialized=c;initializations++;if(gate!=null)try{gate.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}} }
