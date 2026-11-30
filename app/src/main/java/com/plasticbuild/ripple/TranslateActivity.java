package com.plasticbuild.ripple;
import android.os.Bundle;
import android.graphics.Bitmap;
/** Whole-screen translation window. A ComponentActivity so it can host the capture's Ask Brave page itself. */
public final class TranslateActivity extends androidx.activity.ComponentActivity {
    ScreenTranslator.Session session;
    private ScreenSessionDismissal screenDismissal;
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle state){
        setTheme(ThemeSupport.fullTheme(this));
        super.onCreate(state);
        screenDismissal=new ScreenSessionDismissal(this,this::finish,false);
        if(!screenDismissal.check())return;
        Object retained=getLastCustomNonConfigurationInstance();
        session=retained instanceof ScreenTranslator.Session?(ScreenTranslator.Session)retained:null;
        Bitmap image=null;
        if(session==null){
            session=ScreenTranslator.pendingSession;ScreenTranslator.pendingSession=null;
            image=ScreenTranslator.pending;ScreenTranslator.pending=null;
        }
        if(session!=null&&(session.closed||session.bitmap.isRecycled())){session=null;finish();return;}
        if(session!=null){
            ScreenTranslator.configureWindow(getWindow());session.bindHost(this,this::finish);
            ScreenTranslator.activeSession(session);setContentView(ScreenTranslationBrave.content(this,session.root,session.processing,this));session.displayProcessing();return;
        }
        if(image==null){finish();return;}
        ScreenTranslator.configureWindow(getWindow());
        session=new ScreenTranslator.Session(this,image,this::finish);ScreenTranslator.activeSession(session);
        setContentView(ScreenTranslationBrave.content(this,session.root,session.processing,this));session.start();
    }
    @SuppressWarnings("deprecation")
    @Override public Object onRetainCustomNonConfigurationInstance(){return session!=null&&!session.closed?session:null;}
    @Override protected void onResume(){
        super.onResume();if(screenDismissal!=null)screenDismissal.check();
        if(session!=null&&!session.closed&&session.processing!=null)session.processing.hostResumed();
    }
    @Override protected void onPause(){if(screenDismissal!=null)screenDismissal.check();super.onPause();}
    protected void onDestroy(){
        if(screenDismissal!=null){screenDismissal.close();screenDismissal=null;}
        // A late callback from the old host must not detach the replacement's View.
        if(session!=null&&session.hostedBy(this)){
            if(session.root.getParent() instanceof android.view.ViewGroup)((android.view.ViewGroup)session.root.getParent()).removeView(session.root);
            session.detachHost(this);
            if(!isChangingConfigurations()){ScreenTranslationBrave.release(session.processing,this);ScreenTranslator.detached(session);}
        }
        session=null;
        super.onDestroy();
    }
}
