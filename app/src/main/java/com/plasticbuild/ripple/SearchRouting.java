package com.plasticbuild.ripple;
import android.content.Context;
/** Typed entry point shared by OCR and translation selections. */
public final class SearchRouting {
 private SearchRouting(){}
 public static void open(Context context,String url,String engine){if(context!=null&&url!=null&&!url.isEmpty())SearchBridge.openEngine(context,url,engine);}
}
