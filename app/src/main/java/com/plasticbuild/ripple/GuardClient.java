package com.plasticbuild.ripple;
import android.net.http.SslError;
import android.webkit.*;
import java.util.concurrent.atomic.AtomicBoolean;
public class GuardClient extends WebViewClient {
 private static final AtomicBoolean workerConfigured=new AtomicBoolean();
 @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
  return BrowserPrivacy.requestResponse(view,request);
 }
 // The legacy callback cannot distinguish a document from a subresource. Modern requests use the overload above.
 @Override public WebResourceResponse shouldInterceptRequest(WebView view,String url){return BrowserPrivacy.allowRequest(view)&&!BrowserPrivacy.blockTelemetry(view.getContext(),url)?null:BrowserPrivacy.blockedResponse();}
 @Override public void onReceivedSslError(WebView view,SslErrorHandler handler,SslError error){handler.cancel();}
 public static void configure(WebView view){
  BrowserPrivacy.configureCookies(view);
  WebSettings settings=view.getSettings();settings.setAllowFileAccess(false);settings.setAllowContentAccess(false);settings.setAllowFileAccessFromFileURLs(false);settings.setAllowUniversalAccessFromFileURLs(false);settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
  // Chat profiles install their own controller in BrowserPrivacy.attach. This controller is default-profile only.
  BrowserPrivacy.configureDefaultCookies(view.getContext());
  if(workerConfigured.compareAndSet(false,true)){
   final android.content.Context app=view.getContext().getApplicationContext();
   ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient(){@Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request){return BrowserPrivacy.blockTelemetry(app,request.getUrl().toString())||BrowserPrivacy.blockResource(app,request)?BrowserPrivacy.blockedResponse():null;}});
  }
 }
}
