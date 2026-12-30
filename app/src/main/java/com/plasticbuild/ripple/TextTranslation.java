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
    public static void open(Context c,String source,Runnable onReturn) {
        if(source==null || source.trim().isEmpty()){onReturn.run();return;}
        Panel panel=new Panel(c,source);
        panel.onReturn=onReturn;
        panel.show();
    }
    public static void copy(Context c,String text) {
        copy(c, text, ScreenProcessing.current(), false);
    }
    private static void copy(Context c, String text, ScreenProcessing capture, boolean original) {
        if (text == null || text.isEmpty()) return;
        if (!CaptureClipboard.write(c, original ? "Original text" : "English translation", text, capture != null && capture.privateClipboard())) {
            Toast.makeText(c,original ? "Could not copy this text. Try again." : "Could not copy this translation. Try again.",Toast.LENGTH_SHORT).show();
        } else if (android.os.Build.VERSION.SDK_INT < 33) {
            Toast.makeText(c,original ? "Original text copied" : "Translation copied",Toast.LENGTH_SHORT).show();
        }
    }
    static ClipData translationClip(String text, boolean sensitive) {
        return CaptureClipboard.plainText("English translation", text, sensitive);
    }
    static final class Panel {
        final Context context;final String source;final Dialog dialog;
        final TextView status,result,heading;final ScrollView scroll;final Button copyButton,searchButton,retryButton,closeButton;final LinearLayout content;volatile boolean closed,busy;boolean retryNeeded;
        Thread worker;String translated;Runnable onReturn;
        final ScreenProcessing processing=ScreenProcessing.current();
        java.io.Closeable onlineWatch,modeWatch,lifecycleWatch;
        volatile boolean paused;
        boolean resumePending;
        String localAnswer,localStatus,onlineAnswer,onlineError;
        boolean localVerbatim;
        final Button compareButton;
        boolean showingOriginal, holdingLocal;
        private boolean hasHighlight(){
            int start=result.getSelectionStart(),end=result.getSelectionEnd();
            return start>=0 && end>=0 && start!=end;
        }
        private void compare(){
            if(!canAct())return;
            if(holdingLocal)holdingLocal=false;
            else showingOriginal=!showingOriginal;
            // An explicit switch starts with the whole requested version. A later
            // network result must never reset the user's highlight by itself.
            if(result.getText() instanceof android.text.Spannable)
                android.text.Selection.removeSelection((android.text.Spannable)result.getText());
            render();
            scroll.scrollTo(0,0);
        }
        ProcessingState failedSelection;
        Panel(Context c,String text) {
            context=c;source=text;
            content=new LinearLayout(c){protected void onConfigurationChanged(Configuration config){super.onConfigurationChanged(config);theme();}};
            content.setOrientation(LinearLayout.VERTICAL);int pad=(int)(20*c.getResources().getDisplayMetrics().density);
            content.setPadding(pad,pad,pad,pad);
            dialog=new Dialog(c,ThemeSupport.dialogTheme(c));
            LinearLayout header=new LinearLayout(c);header.setGravity(Gravity.CENTER_VERTICAL);
            closeButton=ThemeSupport.closeButton(c,dialog::dismiss);int touch=(int)(48*c.getResources().getDisplayMetrics().density);
            heading=new TextView(c);heading.setText("English translation");heading.setTextSize(20);
            heading.setTypeface(android.graphics.Typeface.create("sans-serif-medium",0));
            heading.setAccessibilityHeading(true);
            header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
            header.addView(closeButton,new LinearLayout.LayoutParams(touch,touch));content.addView(header);
            status=new TextView(c);status.setTextSize(14);status.setPadding(0,pad/2,0,pad/2);status.setTextIsSelectable(true);
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            scroll=new ScrollView(c);
            LinearLayout body=new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            body.addView(status);
            compareButton=new Button(c);
            compareButton.setAllCaps(false);
            compareButton.setMinHeight(touch);
            compareButton.setVisibility(View.GONE);
            compareButton.setOnClickListener(v->compare());
            // Scroll with the text so Copy, Search and Close stay usable in short windows.
            body.addView(compareButton,new LinearLayout.LayoutParams(-1,-2));
            result=new TextView(c);result.setTextSize(18);result.setTextIsSelectable(true);
            result.setLineSpacing(0f,1.18f);
            result.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
            result.setPadding(pad*3/4,pad*3/4,pad*3/4,pad*3/4);
            body.addView(result,new LinearLayout.LayoutParams(-1,-2));
            scroll.addView(body);
            // Let only the passage shrink when space is tight. Keep actions reachable.
            content.addView(scroll,new LinearLayout.LayoutParams(-1,-2,1f));
            LinearLayout actions=new LinearLayout(c);copyButton=new Button(c);copyButton.setText("Copy");searchButton=new Button(c);searchButton.setText("Search");retryButton=new Button(c);retryButton.setText("Retry");
            for(Button action:new Button[]{copyButton,searchButton,retryButton}){action.setAllCaps(false);action.setMinHeight(touch);action.setMinimumWidth(0);action.setMinWidth(0);action.setPadding(pad/4,0,pad/4,0);actions.addView(action,new LinearLayout.LayoutParams(0,-2,1));}
            actions.setPadding(0,pad/2,0,0);
            content.addView(actions);dialog.setContentView(content);
            copyButton.setOnClickListener(v->{String selected=searchText();if(selected!=null)copy(context,selected,processing,showingOriginal || (localVerbatim && translated.equals(localAnswer)));});
            retryButton.setOnClickListener(v->retry());
            if(c instanceof AccessibilityService)dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
            dialog.setOnDismissListener(d->{closed=true;if(worker!=null)worker.interrupt();try{if(onlineWatch!=null)onlineWatch.close();if(modeWatch!=null)modeWatch.close();if(lifecycleWatch!=null)lifecycleWatch.close();}catch(java.io.IOException ignored){}
                Runnable restore=onReturn;onReturn=null;
                if(restore!=null)restore.run();
            });
            AppearanceObserver.observe(content,()->{if(!closed)theme();});
        }
        android.graphics.drawable.GradientDrawable surface(int opacity) {
            android.graphics.drawable.GradientDrawable shape=new android.graphics.drawable.GradientDrawable();
            shape.setCornerRadius(ThemeSupport.cornerRadius(context,16*context.getResources().getDisplayMetrics().density));
            shape.setColor((ThemeSupport.accent(context)&0xffffff)|(opacity<<24));
            return shape;
        }
        void theme(){
            if(content==null)return;
            content.setBackground(ThemeSupport.glassDrawable(context));
            if(status!=null)status.setTextColor(ThemeSupport.text(context));
            if(result!=null){
                result.setTextColor(ThemeSupport.text(context));
                result.setBackground(surface(0x10));
                ThemeSupport.textAction(compareButton,false);
                for(Button action:new Button[]{copyButton,searchButton,retryButton}) {
                    ThemeSupport.textAction(action, action==copyButton);
                }
            }
            if(heading!=null)heading.setTextColor(ThemeSupport.text(context));
            if(dialog!=null && dialog.isShowing()){
                dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.install(dialog.getWindow());dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                closeButton.setTextColor(ThemeSupport.text(context));closeButton.invalidate();
            }
        }
        void show(){
            dialog.show();theme();
            lifecycleWatch=CaptureWorkLifecycle.observe(context,this::pauseWork,this::resumeWork);
            if(processing!=null){
                // Establish text-only routing before the attached picker activates a provider.
                startOnline();
                content.addView(processing.control(context,true),new LinearLayout.LayoutParams(-1,-2));
                modeWatch=processing.observe(this::render);
            }

            searchButton.setOnClickListener(v->{String selected=searchText();if(selected!=null)SearchSupport.open(context,selected,null,dialog::dismiss,this::canAct);});
            start();
        }
        boolean canAct(){
            return !closed && !paused && processing==ScreenProcessing.current() &&
                (processing==null || (onlineWatch!=null && processing.ownsSelection(onlineWatch))) &&
                ScreenSessionDismissal.captureAllowed(context);
        }
        void retry(){
            if(!canAct())return;
            if(failedSelection!=null){
                // Never grant a stale button permission to send a replacement selection or screenshot.
                if(processing!=ScreenProcessing.current() || processing.getState().getValue()!=failedSelection ||
                    !failedSelection.getSelectedTextActive() || !failedSelection.getTranslationAssisted())return;
                if(failedSelection.getTranslationOnlineAuthorized()){
                    // The original one-shot grant was consumed. Only this explicit tap may renew it.
                    if(!ChatRoutingSettings.INSTANCE.localOnly(context))return;
                    failedSelection=null;onlineError=null;
                    processing.retry();
                } else startOnline();
            }
            // Retrying a local failure must not cancel or resend a pending provider request.
            if(localAnswer==null)start();
            else render();
        }
        void startOnline(){
            if(processing==null || closed)return;
            java.io.Closeable previous=onlineWatch;
            onlineAnswer=null;onlineError=null;failedSelection=null;
            onlineWatch=processing.observePanelSelection(source,(text,error)->{
                if(!closed){
                    onlineAnswer=text;onlineError=error;
                    failedSelection=error==null?null:processing.getState().getValue();
                    render();
                }
            });
            try{if(previous!=null)previous.close();}catch(java.io.IOException ignored){}
        }
        void message(String text){status.post(()->updateLocal(text,false));}
        void updateLocal(String text,boolean failed){
            if(closed)return;
            localStatus=text;
            retryNeeded=failed;
            render();
        }
        void render(){
            if(closed)return;
            boolean online=processing!=null && processing.getState().getValue().getTranslationAssisted();
            String provider=processing==null?"Local":processing.getState().getValue().getTranslationLabel();
            String answer=online && onlineAnswer!=null?onlineAnswer:localAnswer;
            if(!online || onlineAnswer==null || localAnswer==null || onlineAnswer.equals(localAnswer))
                holdingLocal=false;
            else if(!showingOriginal && localAnswer.equals(translated) && hasHighlight())
                holdingLocal=true;
            if(answer==null || answer.equals(source))showingOriginal=false;
            translated=showingOriginal?source:holdingLocal?localAnswer:answer;
            boolean canCompare=holdingLocal || (answer!=null && !answer.equals(source));
            compareButton.setVisibility(canCompare?View.VISIBLE:View.GONE);
            compareButton.setText(holdingLocal?"Show "+provider+" translation":
                showingOriginal?"Show translation":"Show original");
            heading.setText(showingOriginal?"Original text":"English translation");
            String shown=translated==null?"":translated;
            if(!android.text.TextUtils.equals(result.getText(),shown)){
                result.setText(shown);
                scroll.scrollTo(0,0);
            }
            result.setVisibility(translated==null?View.GONE:View.VISIBLE);
            copyButton.setEnabled(translated!=null);searchButton.setEnabled(translated!=null);
            copyButton.setAlpha(translated==null?.5f:1f);searchButton.setAlpha(translated==null?.5f:1f);
            boolean resend=online && failedSelection!=null && failedSelection.getTranslationOnlineAuthorized();
            retryButton.setText(resend?"Resend":"Retry");
            retryButton.setContentDescription(resend?"Resend selected text to "+provider:null);
            if(showingOriginal)status.setText("Copy and Search use the original text.");
            else if(holdingLocal)status.setText("Keeping your selection in the on-device translation.");
            else if(online && onlineAnswer!=null)status.setText("English · "+provider);
            else if(online && onlineError!=null)status.setText(onlineError+(localAnswer!=null?" Showing the on-device translation.":
                localStatus!=null?"\n"+localStatus:" Preparing the on-device translation."));
            else if(online)status.setText("Preparing "+provider+(localAnswer!=null?" · showing the on-device translation":
                localStatus!=null?"\n"+localStatus:" · local translation available when ready"));
            else if(translated!=null)status.setText(localVerbatim?"Original text · no translation needed":"English · on-device translation");
            else status.setText(localStatus!=null?localStatus:"Preparing local translation");
            retryButton.setVisibility((online && onlineError!=null) || (retryNeeded && translated==null) ? View.VISIBLE : View.GONE);
        }
        String searchText(){
            if(translated==null || !canAct())return null;
            int a=result.getSelectionStart(),b=result.getSelectionEnd();if(a<0||b<0||a==b)return translated;
            int start=Math.max(0,Math.min(a,b)),end=Math.min(translated.length(),Math.max(a,b));if(start>=end)return translated;
            // Selection offsets are UTF-16. Never send half an emoji or a detached accent.
            java.text.BreakIterator chars=java.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT);
            chars.setText(translated);
            if(!chars.isBoundary(start))start=chars.preceding(start);
            if(!chars.isBoundary(end))end=chars.following(end);
            return translated.substring(start,end);
        }
        void start(){
            if(closed)return;
            if(paused){resumePending=true;return;}
            if(busy)return;
            resumePending=false;
            busy=true;retryNeeded=false;
            retryButton.setVisibility(View.GONE);
            localStatus="Detecting language on this device\u2026";
            worker=new Thread(()->run(),"circle-selected-text-translation");worker.start();
            render();
        }
        void pauseWork(){if(closed||paused)return;paused=true;if(busy){resumePending=true;if(worker!=null)worker.interrupt();}}
        void resumeWork(){if(closed||!paused)return;paused=false;if(resumePending&&!busy)start();}
        void workerFinished(boolean interrupted){busy=false;if(closed)return;if(resumePending){if(!interrupted)resumePending=false;else if(!paused){start();return;}}if(retryNeeded && translated==null)retryButton.setVisibility(View.VISIBLE);}
        void run(){
            TranslationEngine.TaskLease detectorLease=null,translatorLease=null;
            String stage="Language detection";
            try {
                if(closed||paused||Thread.currentThread().isInterrupted())throw new InterruptedException();
                LocalTranslationText selection=new LocalTranslationText(source);
                if(!selection.hasWords()){
                    status.post(()->{if(!closed){localVerbatim=true;localAnswer=source;render();}});
                    return;
                }
                String sample=selection.detectionText();
                TranslationEngine.initialize(context);
                LanguageIdentifier identifier=LanguageIdentification.getClient(new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.01f).build());
                detectorLease=new TranslationEngine.TaskLease(null,identifier::close);
                String tag=TranslationLanguages.resolve(Tasks.await(detectorLease.track(identifier.identifyPossibleLanguages(sample)),30,TimeUnit.SECONDS),sample);
                String language=TranslateLanguage.fromLanguageTag(tag);
                if(language==null)throw new IllegalArgumentException("The source language couldn't be identified reliably or isn't supported.");
                String answer;
                if("en".equals(language))answer=source;
                else {
                    stage="Offline model preparation";
                    Translator client=TranslationEngine.prepare(context,language,this::message);
                    translatorLease=new TranslationEngine.TaskLease(null,client::close);
                    if(closed||paused||Thread.currentThread().isInterrupted())throw new InterruptedException();
                    stage="Translation";message("Translating to English on this device\u2026");
                    answer=TranslationEngine.translate(selection,client,translatorLease,60);
                }
                if(answer==null||answer.trim().isEmpty())throw new IllegalStateException("No translated text was returned. Tap Retry.");
                status.post(()->{if(!closed){localVerbatim="en".equals(language);localAnswer=answer;render();}});
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(Exception | LinkageError e){
                android.util.Log.e("CircleTranslate",stage,e);
                String failure=TranslationEngine.failure(stage,e);
                status.post(()->updateLocal(failure,true));
            }finally{
                if(detectorLease!=null)detectorLease.close();
                if(translatorLease!=null)translatorLease.close();
                final boolean interrupted=Thread.currentThread().isInterrupted();
                status.post(()->workerFinished(interrupted));
            }
        }
    }
}
