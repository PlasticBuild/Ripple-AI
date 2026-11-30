package com.plasticbuild.ripple;

import android.accessibilityservice.AccessibilityService;
import android.app.Dialog;
import android.content.*;
import android.content.res.Configuration;
import android.view.*;
import android.widget.*;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.languageid.*;
import com.google.mlkit.nl.translate.*;
import java.util.concurrent.*;

public final class TextTranslation {
    public static void open(Context c,String source) {
        if(source==null || source.trim().isEmpty()){Toast.makeText(c,"Select text first.",Toast.LENGTH_SHORT).show();return;}
        new Panel(c,source).show();
    }
    public static void copy(Context c,String text) {
        ClipboardManager clipboard=(ClipboardManager)c.getSystemService(Context.CLIPBOARD_SERVICE);
        if(clipboard!=null){clipboard.setPrimaryClip(ClipData.newPlainText("English translation",text));Toast.makeText(c,"Translation copied",Toast.LENGTH_SHORT).show();}
    }
    static final class Panel {
        final Context context;final String source;final Dialog dialog;
        final TextView status,result,heading;final Button copyButton,searchButton,retryButton,closeButton;final LinearLayout content;volatile boolean closed,busy;boolean retryNeeded;
        Thread worker;String translated;
        final ScreenProcessing processing=ScreenProcessing.current();
        java.io.Closeable onlineWatch,modeWatch,lifecycleWatch;
        volatile boolean paused;
        boolean resumePending;
        String localAnswer,onlineAnswer,onlineError;
        Panel(Context c,String text) {
            context=c;source=text;
            content=new LinearLayout(c){protected void onConfigurationChanged(Configuration config){super.onConfigurationChanged(config);theme();}};
            content.setOrientation(LinearLayout.VERTICAL);int pad=(int)(20*c.getResources().getDisplayMetrics().density);
            content.setPadding(pad,pad,pad,pad);
            dialog=new Dialog(c,ThemeSupport.dialogTheme(c));
            LinearLayout header=new LinearLayout(c);header.setGravity(Gravity.CENTER_VERTICAL);
            closeButton=ThemeSupport.closeButton(c,dialog::dismiss);int touch=(int)(48*c.getResources().getDisplayMetrics().density);header.addView(closeButton,new LinearLayout.LayoutParams(touch,touch));
            heading=new TextView(c);heading.setText("Translate to English");heading.setTextSize(20);header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));content.addView(header);
            status=new TextView(c);status.setTextSize(14);status.setPadding(0,pad/2,0,pad/2);status.setTextIsSelectable(true);content.addView(status);
            result=new TextView(c);result.setTextSize(18);result.setTextIsSelectable(true);
            ScrollView scroll=new ScrollView(c);scroll.addView(result);content.addView(scroll,new LinearLayout.LayoutParams(-1,-2));
            LinearLayout actions=new LinearLayout(c);copyButton=new Button(c);copyButton.setText("Copy");searchButton=new Button(c);searchButton.setText("Search");retryButton=new Button(c);retryButton.setText("Retry");
            for(Button action:new Button[]{copyButton,searchButton,retryButton}){action.setAllCaps(false);action.setBackgroundColor(android.graphics.Color.TRANSPARENT);actions.addView(action,new LinearLayout.LayoutParams(0,-2,1));}
            content.addView(actions);dialog.setContentView(content);
            if(c instanceof AccessibilityService)dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
            dialog.setOnDismissListener(d->{closed=true;if(worker!=null)worker.interrupt();try{if(onlineWatch!=null)onlineWatch.close();if(modeWatch!=null)modeWatch.close();if(lifecycleWatch!=null)lifecycleWatch.close();}catch(java.io.IOException ignored){}});
            AppearanceObserver.observe(content,()->{if(!closed)theme();});
        }
        void theme(){
            if(content==null)return;
            content.setBackground(ThemeSupport.glassDrawable(context));
            if(status!=null)status.setTextColor(ThemeSupport.text(context));
            if(result!=null)result.setTextColor(ThemeSupport.text(context));
            if(heading!=null)heading.setTextColor(ThemeSupport.text(context));
            if(dialog!=null && dialog.isShowing()){
                dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.install(dialog.getWindow());dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                for(Button action:new Button[]{copyButton,searchButton,retryButton,closeButton})action.setTextColor(ThemeSupport.text(context));closeButton.invalidate();
            }
        }
        void show(){
            dialog.show();theme();
            lifecycleWatch=CaptureWorkLifecycle.observe(context,this::pauseWork,this::resumeWork);
            if(processing!=null){
                content.addView(processing.control(context,true),new LinearLayout.LayoutParams(-1,-2));
                modeWatch=processing.observe(this::render);
                startOnline();
            }
            copyButton.setOnClickListener(v->{if(translated!=null)copy(context,translated);});
            searchButton.setOnClickListener(v->{String selected=searchText();if(selected!=null)SearchSupport.open(context,selected,dialog::dismiss);});
            retryButton.setOnClickListener(v->{startOnline();start();});start();
        }
        void startOnline(){
            if(processing==null || closed)return;
            try{if(onlineWatch!=null)onlineWatch.close();}catch(java.io.IOException ignored){}
            onlineAnswer=null;onlineError=null;
            onlineWatch=processing.observeSelection(source,(text,error)->{if(!closed){onlineAnswer=text;onlineError=error;render();if(error!=null)retryButton.setVisibility(View.VISIBLE);}});
        }
        void message(String text){status.post(()->{if(!closed && onlineAnswer==null)status.setText(text);});}
        void render(){
            if(closed)return;
            boolean online=processing!=null && processing.getState().getValue().getTranslationAssisted();
            String provider=processing==null?"Local":processing.getState().getValue().getTranslationLabel();
            translated=online && onlineAnswer!=null?onlineAnswer:localAnswer;
            result.setText(translated==null?"":translated);copyButton.setEnabled(translated!=null);searchButton.setEnabled(translated!=null);
            if(online && onlineAnswer!=null)status.setText("English · "+provider);
            else if(online && onlineError!=null)status.setText(onlineError+" Using local translation when ready.");
            else if(online)status.setText("Preparing "+provider+" · local translation available when ready");
            else if(translated!=null)status.setText("English · on-device translation");
            else status.setText("Preparing local translation");
            if(translated!=null && onlineError==null)retryButton.setVisibility(View.GONE);
        }
        String searchText(){
            if(translated==null)return null;
            int a=result.getSelectionStart(),b=result.getSelectionEnd();if(a<0||b<0||a==b)return translated;
            int start=Math.max(0,Math.min(a,b)),end=Math.min(translated.length(),Math.max(a,b));if(start>=end)return translated;
            if(start>0&&start<translated.length()&&Character.isLowSurrogate(translated.charAt(start))&&Character.isHighSurrogate(translated.charAt(start-1)))start--;
            if(end>0&&end<translated.length()&&Character.isLowSurrogate(translated.charAt(end))&&Character.isHighSurrogate(translated.charAt(end-1)))end++;
            return translated.substring(start,end);
        }
        void start(){
            if(closed)return;
            if(paused){resumePending=true;return;}
            if(busy)return;
            resumePending=false;
            busy=true;retryNeeded=false;
            translated=null;result.setText("");copyButton.setEnabled(false);searchButton.setEnabled(false);retryButton.setVisibility(View.GONE);
            status.setText("Detecting language on this device\u2026");
            worker=new Thread(()->run(),"circle-selected-text-translation");worker.start();
            render();
        }
        void pauseWork(){if(closed||paused)return;paused=true;if(busy){resumePending=true;if(worker!=null)worker.interrupt();}}
        void resumeWork(){if(closed||!paused)return;paused=false;if(resumePending&&!busy)start();}
        void workerFinished(boolean interrupted){busy=false;if(closed)return;if(resumePending){if(!interrupted)resumePending=false;else if(!paused){start();return;}}if(retryNeeded)retryButton.setVisibility(View.VISIBLE);}
        void run(){
            LanguageIdentifier identifier=null;Translator client=null;String stage="Language detection";
            try {
                if(closed||paused||Thread.currentThread().isInterrupted())throw new InterruptedException();
                TranslationEngine.initialize(context);
                identifier=LanguageIdentification.getClient(new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.01f).build());
                String tag=TranslationLanguages.resolve(Tasks.await(identifier.identifyPossibleLanguages(source),30,TimeUnit.SECONDS),source);
                String language=TranslateLanguage.fromLanguageTag(tag);
                if(language==null)throw new IllegalArgumentException("The source language couldn't be identified reliably or isn't supported.");
                String answer;
                if("en".equals(language))answer=source;
                else {
                    stage="Offline model preparation";client=TranslationEngine.prepare(context,language,this::message);
                    if(closed||paused||Thread.currentThread().isInterrupted())throw new InterruptedException();
                    stage="Translation";message("Translating to English on this device\u2026");
                    answer=Tasks.await(client.translate(source),60,TimeUnit.SECONDS);
                }
                if(answer==null||answer.trim().isEmpty())throw new IllegalStateException("No translated text was returned. Tap Retry.");
                status.post(()->{if(!closed){localAnswer=answer;render();}});
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(Exception | LinkageError e){
                android.util.Log.e("CircleTranslate",stage,e);message(TranslationEngine.failure(stage,e));
                retryNeeded=true;
            }finally{if(identifier!=null)identifier.close();if(client!=null)client.close();final boolean interrupted=Thread.currentThread().isInterrupted();status.post(()->workerFinished(interrupted));}
        }
    }
}
