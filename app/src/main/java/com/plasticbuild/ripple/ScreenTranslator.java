package com.plasticbuild.ripple;

import android.accessibilityservice.AccessibilityService;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.languageid.*;
import com.google.mlkit.nl.translate.*;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.*;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import java.util.*;
import java.util.concurrent.*;

/** Original on-device translation path and shared selection canvas for cached local/Lumo results. */
public final class ScreenTranslator {
    private static Session active;
    static Bitmap pending;
    static Session prepared, pendingSession;
    private static Bitmap preparedSource;
    static Intent translationIntent(Context context){
        Intent intent=new Intent(context,TranslateActivity.class);
        // The Assistant may own a temporary Ghost screen outside BitmapRepository.
        // Capture the policy before Translate covers and pauses its active bridge.
        SearchBridge.Target target=SearchBridge.current();
        if(target!=null && target.ghostSelection())intent.putExtra(TextSearchResultsActivity.GHOST,true);
        if(!(context instanceof android.app.Activity))intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }
    /** Prepares the unchanged local OCR/translation path without attaching an overlay. */
    public static void prepare(Context context, Bitmap source) {
        if (preparedSource == source && prepared != null) return;
        releasePrepared();
        if (source == null || source.isRecycled()) return;
        preparedSource = source;
        prepared = new Session(context, source, () -> {});
        prepared.start();
    }
    public static void releasePrepared() {
        if (active == prepared) active = null;
        if (prepared != null) prepared.close();
        prepared = null; preparedSource = null; pendingSession = null;
    }
    static void activeSession(Session session) { active=session; if(session!=null)session.presented=true; }
    static void detached(Session session) {
        if (active == session) active = null;
        if (session != prepared) session.close();
    }

    public static void open(Context context, Bitmap source) {
        if (source == null || source.isRecycled()) {
            Toast.makeText(context, "Capture a screen first, then tap Translate.", Toast.LENGTH_LONG).show();
            return;
        }
        if (active != null) return;
        try {
            if (!(context instanceof AccessibilityService)) prepare(context, source);
            if (source == preparedSource && prepared != null && !(context instanceof AccessibilityService)) {
                pendingSession = prepared;
                context.startActivity(translationIntent(context));
                return;
            }
            Bitmap copy = source.copy(Bitmap.Config.ARGB_8888, false);
            if (context instanceof AccessibilityService) {
                Dialog dialog = new Dialog(context, ThemeSupport.fullTheme(context));
                dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
                Session session = new Session(context, copy, dialog::dismiss, source);
                active = session; session.presented=true;
                dialog.setContentView(session.root);
                dialog.setOnDismissListener(d -> { session.close(); active = null; });
                configureWindow(dialog.getWindow());
                dialog.show();
                dialog.getWindow().setLayout(-1, -1);
                session.start();
            } else {
                pending = copy;
                context.startActivity(translationIntent(context));
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            pending = null;
            if (active != null) active.close();
            active = null;
            Toast.makeText(context, "Couldn't open translation. Close Circle to Search and capture the screen again.", Toast.LENGTH_LONG).show();
        }
    }

    static void configureWindow(Window w) {
        w.setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.release(w);
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        WindowManager.LayoutParams p = w.getAttributes();
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        w.setAttributes(p);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    static final class Region {
        Rect box, captureBox; String original, capturedText, translated, language; float height, quality;int block,script;
        int background, foreground; StaticLayout layout;float inkTop,inkHeight;TranslationFitDiagnostics diagnostics;final List<WordBox> words=new ArrayList<>();
        static final class WordBox {final Rect box;final int start,end;WordBox(Rect box,int start,int end){this.box=new Rect(box);this.start=start;this.end=end;}}
        Region(Rect bounds, String text) { box=new Rect(bounds);captureBox=new Rect(bounds);original=capturedText=text;quality=1f;height=box.height(); }
        Region(Text.Line line, float q) {
            box = new Rect(line.getBoundingBox()); captureBox=new Rect(box); original = capturedText = line.getText(); quality = q;
            height = box.height();
            List<Text.Element> elements=new ArrayList<>(line.getElements());boolean rtl=!new java.text.Bidi(original,java.text.Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseIsLeftToRight();
            Collections.sort(elements,(a,b)->{Rect first=a.getBoundingBox(),second=b.getBoundingBox();if(first==null)return second==null?0:1;if(second==null)return -1;return rtl?Integer.compare(second.right,first.right):Integer.compare(first.left,second.left);});
            int cursor=0;for(Text.Element word:elements)cursor=addWord(word.getText(),word.getBoundingBox(),cursor);
        }
        Region(Region source) {
            box=new Rect(source.box);captureBox=new Rect(source.captureBox);original=source.original;capturedText=source.capturedText;quality=source.quality;height=source.height;block=source.block;script=source.script;diagnostics=source.diagnostics;
            for(WordBox word:source.words)words.add(new WordBox(word.box,word.start,word.end));
        }
        Region(ScreenOcr.Line source){box=new Rect(source.box);captureBox=new Rect(source.box);original=capturedText=source.text;quality=source.quality;height=box.height();block=source.block;script=source.script;List<ScreenOcr.Word> sourceWords=new ArrayList<>(source.words);if(!new java.text.Bidi(original,java.text.Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseIsLeftToRight())Collections.reverse(sourceWords);int cursor=0;for(ScreenOcr.Word word:sourceWords)cursor=addWord(word.text,word.box,cursor);}
        int addWord(String text,Rect box,int cursor){
            if(text==null||text.isEmpty()||box==null||box.width()<=0||box.height()<=0)return cursor;
            int start=original.indexOf(text,cursor),end=start<0?-1:start+text.length();
            while(start>=0&&!available(start,end)){start=original.indexOf(text,end);end=start<0?-1:start+text.length();}
            if(start<0){List<FindText.Match> matches=FindText.matches(original,text);for(FindText.Match match:matches)if(match.start>=cursor&&available(match.start,match.end)){start=match.start;end=match.end;break;}if(start<0)for(FindText.Match match:matches)if(available(match.start,match.end)){start=match.start;end=match.end;break;}}
            if(start<0)return cursor;words.add(new WordBox(box,start,end));return Math.max(cursor,end);
        }
        boolean available(int start,int end){for(WordBox word:words)if(word.end>start&&word.start<end)return false;return true;}
    }

    static final class Session {
        final android.content.MutableContextWrapper hostContext;
        Dialog languagePicker,fullTranslation;
        final TranslationRegionCorrection corrections=new TranslationRegionCorrection(this);
        final FrameLayout root; final Overlay canvas; final TextView status; final Button retry,input,output,closeButton;
        final Button findButton,findPrevious,findNext,findClose,saveButton;final EditText findField;final TextView findCount;final LinearLayout findRow;
        LinearLayout bar;volatile boolean busy;boolean retryNeeded;String stage="Initialization";Throwable lastFailure;
        String sourceLanguage="auto",targetLanguage="en";
        // The captured bitmap is fixed for this session; only complete OCR is reused.
        List<Region> recognized;
        String recognizedProfile;
        ScreenOcr.Diagnostics recognizedDiagnostics;
        final TranslationMemo memo=new TranslationMemo(256);
        String lastStatus;
        Runnable closeAction;
        final ScreenProcessing processing;
        java.io.Closeable processingWatch;
        java.io.Closeable lifecycleWatch;
        volatile boolean paused;
        boolean resumePending;
        List<Region> localResults=new ArrayList<>(),localOriginals=new ArrayList<>();
        final Button modeButton;
        boolean showingOnline,saving,presented,translationSaveClaimed;
        kotlinx.coroutines.Job autoSaveJob;
        final Bitmap captureOwner;
        List<Region> displayed;
        final Bitmap bitmap;final Handler main=new Handler(Looper.getMainLooper());volatile boolean closed;Thread worker;
        final Object workerLifetime=new Object();boolean workerRetired=true;
        Session(Context initialContext,Bitmap image,Runnable close){this(initialContext,image,close,image);}
        Session(Context initialContext,Bitmap image,Runnable close,Bitmap owner){
            hostContext=new android.content.MutableContextWrapper(initialContext);
            final Context context=hostContext;
            captureOwner=owner;
            bitmap=image;closeAction=close;processing=ScreenProcessing.current();
            root=new FrameLayout(context){protected void onConfigurationChanged(android.content.res.Configuration c){super.onConfigurationChanged(c);applyTheme();}};root.setBackgroundColor(Color.BLACK);
            canvas=new Overlay(context,image);canvas.search=selected->{hideKeyboard();SearchSupport.open(hostContext.getBaseContext(),selected,searchContext(),()->closeAction.run(),()->!closed&&!paused&&root.isAttachedToWindow());};canvas.fullTranslation=corrections::show;canvas.original=true;root.addView(canvas,new FrameLayout.LayoutParams(-1,-1));
            bar=new LinearLayout(context);bar.setOrientation(LinearLayout.VERTICAL);bar.setPadding(dp(context,8),dp(context,4),dp(context,8),dp(context,4));
            LinearLayout languages=new LinearLayout(context);languages.setGravity(Gravity.CENTER_VERTICAL);
            CaptureToolbarPosition headerPosition=CaptureToolbarPosition.forHeader(captureOwner);
            CaptureToolbarSwipeLayout header=new CaptureToolbarSwipeLayout(context,headerPosition);header.setContentDescription("Close and Find controls");
            closeButton=ThemeSupport.closeButton(context,()->closeAction.run());
            header.addView(closeButton,new FrameLayout.LayoutParams(dp(context,48),dp(context,48),Gravity.START));
            root.addView(header,new FrameLayout.LayoutParams(-1,dp(context,48),Gravity.TOP));
            input=button(context,"Input: Auto detect");output=button(context,"Output: English");
            input.setOnClickListener(v->pickLanguage(true));output.setOnClickListener(v->pickLanguage(false));
            languages.addView(input,new LinearLayout.LayoutParams(0,dp(context,48),1));languages.addView(output,new LinearLayout.LayoutParams(0,dp(context,48),1));
            findButton=button(context,"Find");findButton.setContentDescription("Find words on this screen");findButton.setOnClickListener(v->showFind());languages.addView(findButton,new LinearLayout.LayoutParams(0,dp(context,48),1));
            saveButton=button(context,"Save");saveButton.setContentDescription("Save translated screen");saveButton.setEnabled(false);saveButton.setOnClickListener(v->saveTranslated());languages.addView(saveButton,new LinearLayout.LayoutParams(0,dp(context,48),1));
            for(Button control:new Button[]{input,output,findButton,saveButton}){control.setGravity(Gravity.CENTER);control.setMaxLines(2);control.setEllipsize(android.text.TextUtils.TruncateAt.END);control.setPadding(dp(context,6),0,dp(context,6),0);}
            bar.addView(languages);
            modeButton=processing==null?button(context,"Local"):processing.control(context,true);
            modeButton.setEnabled(processing!=null);
            CaptureToolbarPosition toolbarPosition=CaptureToolbarPosition.forCapture(captureOwner);
            LinearLayout modeRow=new LinearLayout(context);modeRow.setGravity(Gravity.CENTER_VERTICAL);
            modeRow.addView(modeButton,new LinearLayout.LayoutParams(0,dp(context,48),1));
            bar.addView(modeRow,new LinearLayout.LayoutParams(-1,-2));
            findRow=new LinearLayout(context);findRow.setGravity(Gravity.CENTER_VERTICAL);findRow.setVisibility(View.GONE);
            findField=new EditText(context);findField.setHint("Find on screen");findField.setTextSize(14);findField.setSingleLine(true);findField.setBackgroundColor(Color.TRANSPARENT);findField.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);findField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);findRow.addView(findField,new LinearLayout.LayoutParams(0,dp(context,44),1));
            findCount=new TextView(context);findCount.setTextSize(12);findCount.setGravity(Gravity.CENTER);findCount.setText("0 / 0");findRow.addView(findCount,new LinearLayout.LayoutParams(dp(context,52),-2));
            findPrevious=button(context,"\u2039");findPrevious.setTextSize(24);findPrevious.setContentDescription("Previous match");findPrevious.setOnClickListener(v->canvas.moveFind(-1));findRow.addView(findPrevious,new LinearLayout.LayoutParams(dp(context,36),dp(context,44)));
            findNext=button(context,"\u203a");findNext.setTextSize(24);findNext.setContentDescription("Next match");findNext.setOnClickListener(v->canvas.moveFind(1));findRow.addView(findNext,new LinearLayout.LayoutParams(dp(context,36),dp(context,44)));
            findClose=button(context,"\u00d7");findClose.setTextSize(22);findClose.setContentDescription("Close Find");findClose.setOnClickListener(v->hideFind());findRow.addView(findClose,new LinearLayout.LayoutParams(dp(context,36),dp(context,44)));
            FrameLayout.LayoutParams findPosition=new FrameLayout.LayoutParams(-1,dp(context,48),Gravity.START);findPosition.setMarginStart(dp(context,64));header.addView(findRow,findPosition);
            canvas.findChanged=this::updateFindCount;
            findField.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int count,int after){}public void onTextChanged(CharSequence s,int start,int before,int count){canvas.find(s.toString());}public void afterTextChanged(Editable value){}});
            findField.setOnEditorActionListener((view,action,event)->{if(action==EditorInfo.IME_ACTION_SEARCH){hideKeyboard();canvas.moveFind(1);return true;}return false;});
            retry=button(context,"Retry");retry.setVisibility(View.GONE);retry.setOnClickListener(v->{if(processing!=null)processing.retry();start();});bar.addView(retry);
            status=new TextView(context);status.setTextSize(12);status.setPadding(dp(context,8),0,dp(context,8),dp(context,5));status.setVisibility(View.GONE);bar.addView(status);
            CaptureToolbarSwipeLayout swipeDock=new CaptureToolbarSwipeLayout(context,toolbarPosition);
            swipeDock.addView(bar,new FrameLayout.LayoutParams(-1,-2));
            FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);root.addView(swipeDock,p);
            CaptureToolbarDock.attachPair(root,swipeDock,toolbarPosition,header,headerPosition);
            canvas.toolbarPosition=toolbarPosition;canvas.toolbarDock=swipeDock;
            CaptureToolbarDock.accessibilityMove(canvas,toolbarPosition);
            swipeDock.addOnLayoutChangeListener((v,l,t,r,b,oldL,oldT,oldR,oldB)->canvas.invalidate());
            swipeDock.observeDockFrames(()->canvas.invalidate());
            root.setFocusableInTouchMode(true);root.requestFocus();root.setOnKeyListener((v,key,event)->{if(key==KeyEvent.KEYCODE_BACK && event.getAction()==KeyEvent.ACTION_UP){closeAction.run();return true;}return false;});applyTheme();
            AppearanceObserver.observe(root,()->{if(!closed){applyTheme();canvas.invalidate();}});
            if(processing!=null)processingWatch=processing.observe(this::displayProcessing);
            lifecycleWatch=CaptureWorkLifecycle.observe(initialContext,this::pauseWork,this::resumeWork);
        }
        // Keep the same worker, bitmap and selections through Activity recreation,
        // while dialogs and services use the replacement Activity's window context.
        void bindHost(Context host,Runnable close){hostContext.setBaseContext(host);closeAction=close;applyTheme();}
        boolean hostedBy(Context host){return hostContext.getBaseContext()==host;}
        void detachHost(Context host){
            if(!hostedBy(host))return;
            corrections.cancel();dismissFullTranslation();
            if(languagePicker!=null){languagePicker.dismiss();languagePicker=null;}
            hideKeyboard();closeAction=()->{};hostContext.setBaseContext(host.getApplicationContext());
        }
        String languageName(String tag){return "auto".equals(tag)?"Auto detect":new Locale(tag).getDisplayLanguage(Locale.ENGLISH);}
        void dismissFullTranslation(){Dialog dialog=fullTranslation;fullTranslation=null;if(dialog!=null)dialog.dismiss();}
        void showFullTranslation(Region region){
            dismissFullTranslation();if(closed||paused||!root.isAttachedToWindow()||region==null||region.translated==null||region.translated.trim().isEmpty())return;
            Context context=hostContext.getBaseContext();if(context instanceof android.content.MutableContextWrapper)context=((android.content.MutableContextWrapper)context).getBaseContext();
            final Dialog dialog=new Dialog(context,ThemeSupport.dialogTheme(context));if(context instanceof AccessibilityService)dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
            LinearLayout panel=new LinearLayout(context);panel.setOrientation(LinearLayout.VERTICAL);int pad=dp(context,16);panel.setPadding(pad,pad,pad,pad);panel.setBackground(ThemeSupport.glassDrawable(context));
            LinearLayout header=new LinearLayout(context);header.setGravity(Gravity.CENTER_VERTICAL);TextView title=new TextView(context);title.setText("Translation");title.setTextSize(16);title.setTextColor(ThemeSupport.text(context));header.addView(title,new LinearLayout.LayoutParams(0,-2,1));header.addView(ThemeSupport.closeButton(context,dialog::dismiss),new LinearLayout.LayoutParams(dp(context,48),dp(context,48)));panel.addView(header);
            TextView text=new TextView(context);text.setText(fullTranslationText(hostContext.getBaseContext(),region));text.setTextSize(16);text.setTextIsSelectable(true);text.setTextColor(ThemeSupport.text(context));ScrollView scroll=new ScrollView(context);scroll.addView(text);panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
            NativeAppFontBinding.bind(panel);dialog.setContentView(panel);dialog.show();android.util.DisplayMetrics metrics=context.getResources().getDisplayMetrics();dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.install(dialog.getWindow());dialog.getWindow().setLayout(Math.max(dp(context,160),metrics.widthPixels-dp(context,32)),Math.max(dp(context,160),(int)(metrics.heightPixels*.65f)));fullTranslation=dialog;dialog.setOnDismissListener(ignored->{if(fullTranslation==dialog)fullTranslation=null;});
        }
        void showFind(){findRow.setVisibility(View.VISIBLE);updateFindCount();findField.requestFocus();InputMethodManager keyboard=(InputMethodManager)root.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);if(keyboard!=null)keyboard.showSoftInput(findField,InputMethodManager.SHOW_IMPLICIT);}
        void hideKeyboard(){InputMethodManager keyboard=(InputMethodManager)root.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);if(keyboard!=null)keyboard.hideSoftInputFromWindow(findField.getWindowToken(),0);}
        void hideFind(){hideKeyboard();findField.setText("");findRow.setVisibility(View.GONE);root.requestFocus();}
        void updateFindCount(){findCount.setText((canvas.findMatches.isEmpty()?0:canvas.findIndex+1)+" / "+canvas.findMatches.size());boolean matches=!canvas.findMatches.isEmpty();findPrevious.setEnabled(matches);findNext.setEnabled(matches);}
        void pickLanguage(boolean source){
            if(busy)return;
            List<String> tags=new ArrayList<>(TranslateLanguage.getAllLanguages());Collections.sort(tags,(a,b)->languageName(a).compareToIgnoreCase(languageName(b)));if(source)tags.add(0,"auto");
            Dialog picker=new Dialog(root.getContext(),ThemeSupport.dialogTheme(root.getContext()));
            languagePicker=picker;picker.setOnDismissListener(d->{if(languagePicker==picker)languagePicker=null;});
            if(hostContext.getBaseContext() instanceof AccessibilityService)picker.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
            LinearLayout panel=new LinearLayout(root.getContext());panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(root.getContext(),12),dp(root.getContext(),10),dp(root.getContext(),12),dp(root.getContext(),10));
            GradientDrawable glass=ThemeSupport.glassDrawable(root.getContext());glass.setCornerRadius(dp(root.getContext(),20));panel.setBackground(glass);
            LinearLayout header=new LinearLayout(root.getContext());header.setGravity(Gravity.CENTER_VERTICAL);
            Button pickerClose=ThemeSupport.closeButton(root.getContext(),picker::dismiss);header.addView(pickerClose,new LinearLayout.LayoutParams(dp(root.getContext(),48),dp(root.getContext(),48)));
            TextView title=new TextView(root.getContext());title.setText(source?"Input language":"Output language");title.setTextColor(ThemeSupport.text(root.getContext()));title.setTextSize(18);header.addView(title,new LinearLayout.LayoutParams(0,-2,1));panel.addView(header);
            ListView list=new ListView(root.getContext());list.setDivider(null);list.setAdapter(new BaseAdapter(){
                public int getCount(){return tags.size();}public Object getItem(int p){return tags.get(p);}public long getItemId(int p){return p;}
                public View getView(int p,View old,android.view.ViewGroup parent){TextView row=old instanceof TextView?(TextView)old:new TextView(root.getContext());String tag=tags.get(p);boolean selected=tag.equals(source?sourceLanguage:targetLanguage);row.setText((selected?"\u2713  ":"    ")+languageName(tag));row.setTextColor(ThemeSupport.text(root.getContext()));row.setTextSize(16);row.setPadding(dp(root.getContext(),10),dp(root.getContext(),12),dp(root.getContext(),10),dp(root.getContext(),12));return row;}
            });
            list.setOnItemClickListener((parent,view,pos,id)->{if(source)sourceLanguage=tags.get(pos);else targetLanguage=tags.get(pos);input.setText("Input: "+languageName(sourceLanguage));output.setText("Output: "+languageName(targetLanguage));canvas.original=true;canvas.clearSelection();canvas.regions.clear();canvas.invalidate();status.setVisibility(View.GONE);retry.setVisibility(View.GONE);picker.dismiss();if(processing!=null)processing.languages(sourceLanguage,targetLanguage);start();});
            panel.addView(list,new LinearLayout.LayoutParams(-1,Math.min(dp(root.getContext(),420),root.getHeight()/2)));
            picker.setContentView(panel);picker.getWindow().setBackgroundDrawableResource(android.R.color.transparent);WindowBackdropBlur.install(picker.getWindow());picker.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);picker.show();picker.getWindow().setLayout(Math.min(root.getWidth()-dp(root.getContext(),24),dp(root.getContext(),360)),-2);
        }
        String searchContext(){
            StringBuilder text=new StringBuilder();
            for(Region region:localOriginals){if(text.length()>0)text.append('\n');text.append(region.original);if(text.length()>=SelectedTextSearch.MAX_CONTEXT)break;}
            return text.length()==0?null:text.substring(0,Math.min(text.length(),SelectedTextSearch.MAX_CONTEXT));
        }
        void applyTheme(){if(bar==null || status==null)return;GradientDrawable bg=ThemeSupport.glassDrawable(root.getContext());bg.setCornerRadius(dp(root.getContext(),20));CapturePanelBackground.set(bar,canvas,bitmap,canvas::captureDisplayBounds,dp(root.getContext(),20),bg);GradientDrawable findGlass=ThemeSupport.glassDrawable(root.getContext());findGlass.setCornerRadius(dp(root.getContext(),24));CapturePanelBackground.set(findRow,canvas,bitmap,canvas::captureDisplayBounds,dp(root.getContext(),24),findGlass);int text=ThemeSupport.text(root.getContext());closeButton.setTextColor(text);closeButton.invalidate();status.setTextColor(text);retry.setTextColor(text);input.setTextColor(text);output.setTextColor(text);findButton.setTextColor(text);saveButton.setTextColor(text);findField.setTextColor(text);findField.setHintTextColor((text&0xffffff)|0x99000000);findCount.setTextColor(text);findPrevious.setTextColor(text);findNext.setTextColor(text);findClose.setTextColor(text);}
        void updateSave(){saveButton.setEnabled(!closed&&!saving&&!canvas.original&&canvas.hasPaintedTranslation());}
        void saveTranslated(){
            if(closed||saving||canvas.original||!canvas.hasPaintedTranslation())return;
            final Bitmap rendered;
            final int originalRegions=canvas.unpaintedRegionCount();
            try{rendered=canvas.renderedImage();}
            catch(OutOfMemoryError|RuntimeException failure){Toast.makeText(root.getContext(),"Could not prepare the translated image. Try again after translation finishes.",Toast.LENGTH_LONG).show();return;}
            translationSaveClaimed=true;saving=true;saveButton.setText("Saving\u2026");updateSave();
            ScreenImageSave.saveTranslated(hostContext.getBaseContext(),rendered,result->{
                saving=false;if(closed)return;saveButton.setText("Save");updateSave();
                String message=result.message();
                if(originalRegions>0&&(result.getGallerySaved()||result.getSnapshotSaved()))message+=" Some text stays original in the saved image; tap it in the translation view for the full translation.";
                Toast.makeText(root.getContext(),message,Toast.LENGTH_LONG).show();
            });
        }
        void displayProcessing(){
            if(closed)return;
            OnlineScreenResult online=processing==null?null:processing.currentResult();
            boolean useOnline=processing!=null && processing.getState().getValue().getTranslationAssisted() && online!=null && sourceLanguage.equals(online.getSource()) && targetLanguage.equals(online.getTarget());
            List<Region> shown=useOnline?online.getTranslations():localResults;
            if(displayed!=shown || showingOnline!=useOnline){
                corrections.cancel();corrections.edits.observe(shown,sourceLanguage,targetLanguage,useOnline);translationSaveClaimed=false;displayed=shown;canvas.regions.clear();canvas.regions.addAll(corrections.edits.view(shown));canvas.original=false;canvas.clearSelection();
                canvas.setFindOriginals(useOnline?online.getOriginals():localOriginals);canvas.refreshFind();canvas.invalidate();
            }
            showingOnline=useOnline;
            String detail=processing==null?null:processing.getState().getValue().getTranslationDetail();
            String partial=useOnline?online.getPartialDetail():null;
            if(useOnline){status.setVisibility(partial==null?View.GONE:View.VISIBLE);retry.setVisibility(partial==null?View.GONE:View.VISIBLE);if(partial!=null)status.setText(partial);}
            else if(detail!=null){status.setText(detail);status.setVisibility(View.VISIBLE);retry.setVisibility(processing.getState().getValue().getFailure()!=null?View.VISIBLE:View.GONE);}
            else if(!busy){status.setText(lastStatus==null?"":lastStatus);status.setVisibility(retryNeeded || localResults.isEmpty()?View.VISIBLE:View.GONE);retry.setVisibility(retryNeeded?View.VISIBLE:View.GONE);}
            modeButton.setText(processing==null?"Local":processing.getState().getValue().getTranslationLabel()+"  \u25BE");
            modeButton.setEnabled(processing!=null);
            updateSave();
            int unpainted=canvas.unpaintedRegionCount();
            if(unpainted>0&&!retryNeeded&&(useOnline||!busy&&detail==null)){status.setText((partial==null?"":partial+"\n")+unpainted+" of "+shown.size()+" translations need more room. Tap their original text to read them.");status.setVisibility(View.VISIBLE);}
            canvas.effects.setProcessing(!paused&&(busy||processing!=null&&processing.getState().getValue().getPreparing()&&processing.getState().getValue().getTranslationAssisted()));corrections.refreshControls();
        }
        void refreshCorrectedRegions(){if(closed||displayed==null)return;translationSaveClaimed=false;canvas.regions.clear();canvas.regions.addAll(corrections.edits.view(displayed));canvas.clearSelection();canvas.refreshFind();canvas.invalidate();updateSave();}
        void start(){if(closed)return;if(paused){resumePending=true;return;}if(busy)return;corrections.reset();resumePending=false;busy=true;retryNeeded=false;lastFailure=null;lastStatus=null;stage="Initialization";canvas.selectionLocale=new Locale(targetLanguage);applyTheme();input.setEnabled(false);output.setEnabled(false);canvas.original=true;canvas.clearSelection();canvas.regions.clear();localResults.clear();localOriginals.clear();canvas.refreshFind();canvas.invalidate();retry.setVisibility(View.GONE);status.setText("Reading screen...");status.setVisibility(View.VISIBLE);markWorkerStarted();try{worker=new Thread(this::run,"circle-screen-translation");worker.start();}catch(RuntimeException|Error failure){busy=false;markWorkerRetired();throw failure;}displayProcessing();}
        void pauseWork(){if(closed||paused)return;paused=true;corrections.cancel();dismissFullTranslation();canvas.effects.setProcessing(false);if(busy){resumePending=true;if(worker!=null)worker.interrupt();}}
        void resumeWork(){if(closed||!paused)return;paused=false;if(resumePending&&!busy)start();else displayProcessing();}
        void workerFinished(boolean interrupted){busy=false;if(closed)return;if(resumePending){if(!interrupted)resumePending=false;else if(!paused){start();return;}}input.setEnabled(true);output.setEnabled(true);if(retryNeeded)retry.setVisibility(View.VISIBLE);displayProcessing();}
        void update(String message){if(message.equals(lastStatus))return;lastStatus=message;main.post(()->{if(!closed && !showingOnline){status.setText(message);status.setVisibility(View.VISIBLE);}});}
        void check()throws InterruptedException{if(closed || paused || Thread.currentThread().isInterrupted())throw new InterruptedException();}
        void saveAutomaticallyOnClose(){
            Context app=hostContext.getBaseContext().getApplicationContext();
            if(!presented||busy||saving||translationSaveClaimed||canvas.original||!canvas.hasPaintedTranslation()||
                !ScreenImageSavePreferences.translatedAutomatic(app)||GhostPreferences.INSTANCE.keepOn(app)||
                !com.plasticbuild.ripple.data.BitmapRepository.INSTANCE.captureIsPublic(captureOwner))return;
            try { Bitmap rendered=canvas.renderedImage();translationSaveClaimed=true;autoSaveJob=ScreenImageSave.saveTranslatedAutomatically(app,rendered); }
            catch(OutOfMemoryError|RuntimeException failure){Toast.makeText(app,"Could not automatically save the translated screen. Use Save before closing to retry.",Toast.LENGTH_LONG).show();}
        }
        void releaseWorkerCache(){recognized=null;recognizedProfile=null;recognizedDiagnostics=null;memo.clear();}
        void markWorkerStarted(){synchronized(workerLifetime){workerRetired=false;}}
        void markWorkerRetired(){synchronized(workerLifetime){workerRetired=true;if(closed)releaseWorkerCache();}}
        void markClosing(){synchronized(workerLifetime){closed=true;if(workerRetired)releaseWorkerCache();}}
        void close(){if(closed)return;saveAutomaticallyOnClose();markClosing();corrections.reset();dismissFullTranslation();canvas.effects.close();CapturePanelBackground.release(bar);CapturePanelBackground.release(findRow);if(lifecycleWatch!=null)try{lifecycleWatch.close();}catch(java.io.IOException ignored){}lifecycleWatch=null;detachHost(hostContext.getBaseContext());if(processingWatch!=null)try{processingWatch.close();}catch(java.io.IOException ignored){}processingWatch=null;if(worker!=null)worker.interrupt();main.removeCallbacksAndMessages(null);}
        String detect(LanguageIdentifier detector,TranslationEngine.TaskLease lifetime,String text,boolean independent)throws Exception {
            return memo.language((independent?"line\u0000":"")+text,()->{
                List<IdentifiedLanguage> candidates=Tasks.await(lifetime.track(detector.identifyPossibleLanguages(text)),20,TimeUnit.SECONDS);
                String context=TranslationLanguages.resolve(candidates,text);
                if(independent){memo.language(text,()->context);return TranslationLanguages.confident(candidates,text);}
                return context;
            });
        }

        void run() {
            LanguageIdentifier identifier = null;
            TranslationEngine.TaskLease identifierLifetime=null;
            Map<String,Translator> clients = new HashMap<>();
            Map<String,TranslationEngine.TaskLease> clientLifetimes = new HashMap<>();
            try {
                TranslationEngine.initialize(root.getContext());
                int ocrErrors=0;
                String ocrProfile=OcrProfiles.selected(root.getContext());
                final boolean debugFit=TranslationFitDiagnostics.enabled(root.getContext());
                ScreenOcr.Diagnostics ocrDiagnostics=debugFit?recognizedDiagnostics:null;
                List<Region> regions;
                if(recognized!=null && ocrProfile.equals(recognizedProfile)) {
                    update("Reusing text from this captured screen...");
                    regions=copyRegions(recognized);
                } else {
                    ocrDiagnostics=debugFit?new ScreenOcr.Diagnostics():null;
                    ScreenOcr candidates = new ScreenOcr(ocrDiagnostics);
                    InputImage input=InputImage.fromBitmap(bitmap,0);
                    boolean latinOnly=false;
                    AdaptiveOcr adaptive=OcrProfiles.AUTO.equals(ocrProfile)?new AdaptiveOcr(bitmap):null;
                for(int script=0;script<5;script++) {
                    check(); stage="Screen recognition ("+(script+1)+"/5)"; update("Reading screen - " + (script+1) + "/5");
                    TextRecognizer reader = null;
                    TranslationEngine.TaskLease readerLifetime=null;
                    if(ocrDiagnostics!=null)ocrDiagnostics.reader(script,ScreenOcr.Diagnostics.ReaderState.STARTED);
                    try {
                        switch(script) {
                            case 1: reader=TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());break;
                            case 2: reader=TextRecognition.getClient(new DevanagariTextRecognizerOptions.Builder().build());break;
                            case 3: reader=TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());break;
                            case 4: reader=TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());break;
                            default: reader=TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
                        }
                        final TextRecognizer ownedReader=reader;
                        readerLifetime=new TranslationEngine.TaskLease(new Object[]{bitmap,input},ownedReader::close);
                        Text text=Tasks.await(readerLifetime.track(reader.process(input)),60,TimeUnit.SECONDS);
                        check();
                        candidates.add(text,script,bitmap.getWidth(),bitmap.getHeight());
                        if(ocrDiagnostics!=null)ocrDiagnostics.reader(script,ScreenOcr.Diagnostics.ReaderState.COMPLETE);
                        if(adaptive!=null)adaptive.observe(text,script);
                        if(script==0 && OcrFastPath.useLatinOnly(bitmap,text)){latinOnly=true;break;}
                    } catch(ExecutionException | TimeoutException e) { if(ocrDiagnostics!=null)ocrDiagnostics.reader(script,ScreenOcr.Diagnostics.ReaderState.FAILED);if(adaptive!=null)adaptive.unavailable();ocrErrors++;lastFailure=e;android.util.Log.e("CircleTranslate",stage,e); }
                    finally {if(readerLifetime!=null)readerLifetime.closeAndAwait();else if(reader!=null)reader.close();}
                }
                if(!latinOnly && !OcrProfiles.FAST.equals(ocrProfile)){
                check();stage="Additional script recognition";update("Reading additional writing systems on this device...");
                try{List<ExpandedOcr.Row> rows=ExpandedOcr.read(root.getContext(),bitmap);candidates.addExpanded(rows,bitmap.getWidth(),bitmap.getHeight());if(adaptive!=null)adaptive.observeExpanded(rows);}
                catch(InterruptedException e){throw e;}
                catch(Exception | LinkageError e){if(adaptive!=null)adaptive.unavailable();ocrErrors++;lastFailure=e;android.util.Log.e("CircleTranslate",stage,e);}
                }
                if(OcrProfiles.QUALITY.equals(ocrProfile) || adaptive!=null && adaptive.useQuality()){
                    check();stage="Quality text recognition";update("Reading with quality English and Turkish models...");
                    try{candidates.addExpanded(QualityOcr.lines(root.getContext(),bitmap),bitmap.getWidth(),bitmap.getHeight());}
                    catch(InterruptedException e){throw e;}
                    catch(Exception | LinkageError e){ocrErrors++;lastFailure=e;android.util.Log.w("CircleTranslate","Quality pass failed; retaining preferred OCR",e);}
                }
                check();
                boolean optionalComplete=candidates.recover(bitmap,this::check);
                check();regions=new ArrayList<>();
                for(ScreenOcr.Line line:candidates.lines()){ regions.add(new Region(line)); }

                // An optional miss retains usable text but must allow a later explicit retry to rescan.
                if(ocrErrors==0 && optionalComplete && !regions.isEmpty()){recognized=copyRegions(regions);recognizedProfile=ocrProfile;recognizedDiagnostics=ocrDiagnostics;}
                }
                if(regions.isEmpty()) {
                    update(ocrErrors>0 ? TranslationEngine.failure("Screen recognition",lastFailure) : "No readable text found. Try a clearer screen with larger text.");
                    retryNeeded=true; return;
                }
                for(Region region:regions)region.diagnostics=null;
                if(debugFit)TranslationFitDiagnostics.attach(regions,TranslationFitDiagnostics.Origin.LOCAL_OCR,ocrDiagnostics);
                if("auto".equals(sourceLanguage))identifier=LanguageIdentification.getClient(new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.01f).build());
                if(identifier!=null){final LanguageIdentifier ownedIdentifier=identifier;identifierLifetime=new TranslationEngine.TaskLease(null,ownedIdentifier::close);}
                final LanguageIdentifier detector=identifier;
                stage="Language detection";update("Detecting languages on this device...");
                final TranslationEngine.TaskLease detectionLifetime=identifierLifetime;
                ScreenTranslationPlan.assignLanguages(regions,sourceLanguage,(text,independent)->{
                    check();return detect(detector,detectionLifetime,text,independent);
                });
                final List<Region> findOriginals=copyRegions(regions);
                main.post(()->{if(!closed&&!paused){localOriginals=findOriginals;displayProcessing();}});
                List<Region> units=ScreenTranslationPlan.units(regions);
                int translated=0, english=0, skipped=0, failed=0, verbatim=0;
                String targetName=languageName(targetLanguage);
                Set<String> unavailable=new HashSet<>();
                List<Region> translatedRegions=new ArrayList<>();
                List<Rect> sourceBoxes=new ArrayList<>(),paintedBoxes=new ArrayList<>();for(Region unit:units)sourceBoxes.add(new Rect(unit.box));
                RegionScratch scratch=null;
                for(int regionIndex=0;regionIndex<units.size();regionIndex++) {Region r=units.get(regionIndex);
                    check();
                    if(r.diagnostics!=null)r.diagnostics.group(regionIndex,regionIndex,units.size(),units.size());
                    if(ScreenTranslationPlan.VERBATIM.equals(r.language)){verbatim++;continue;}
                    String language=TranslateLanguage.fromLanguageTag(r.language);
                    if(targetLanguage.equals(language)){english++;continue;}
                    if(language==null){skipped++;continue;}
                    String remembered=memo.translation(language,targetLanguage,r.original);
                    if(remembered!=null) {
                        r.translated=remembered;
                        if(r.translated.equals(r.original)){skipped++;continue;}
                        if(scratch==null)scratch=new RegionScratch();
                        if(!prepareExpandedRegion(bitmap,r,scratch,sourceBoxes,regionIndex,paintedBoxes)){failed++;lastFailure=new IllegalStateException("Translated text did not fit its original area. The original text was kept.");continue;}
                        translated++;translatedRegions.add(r);continue;
                    }
                    if(unavailable.contains(language)){failed++;continue;}
                    Translator client=clients.get(language);
                    if(client==null) {
                        stage="Offline model preparation";
                        try {
                            client=TranslationEngine.prepare(root.getContext(),language,targetLanguage,this::update);
                            clients.put(language,client);
                            final Translator ownedClient=client;
                            clientLifetimes.put(language,new TranslationEngine.TaskLease(null,ownedClient::close));
                        } catch(InterruptedException e){throw e;}
                        catch(Exception e){unavailable.add(language);failed++;lastFailure=e;continue;}
                    }
                    check(); stage="Translation";update("Translating into "+targetName+" on this device...");
                    try {
                        LocalTranslationText text=new LocalTranslationText(ScreenTranslationPlan.translationText(r.original));
                        r.translated=TranslationEngine.translate(text,client,clientLifetimes.get(language),30);
                        check();
                        if(r.translated==null || r.translated.trim().isEmpty() || r.translated.equals(r.original)){skipped++;continue;}
                        if(scratch==null)scratch=new RegionScratch();
                        if(!prepareExpandedRegion(bitmap,r,scratch,sourceBoxes,regionIndex,paintedBoxes)){failed++;lastFailure=new IllegalStateException("Translated text did not fit its original area. The original text was kept.");continue;}
                        memo.rememberTranslation(language,targetLanguage,r.original,r.translated);translated++;
                        translatedRegions.add(r);
                    }catch(ExecutionException | TimeoutException e){failed++;lastFailure=e;}
                }
                if(failed>0 || ocrErrors>0){retryNeeded=true;String summary="";if(translated>0){summary=translated+(translated==1?" translation is available.":" translations are available.");if(failed>0)summary+=" "+failed+(failed==1?" text region could not be translated.":" text regions could not be translated.");if(ocrErrors>0)summary+=" Screen text recognition was incomplete.";if("auto".equals(sourceLanguage))summary+=" Source languages were selected by auto-detect.";summary+="\n";}update(summary+TranslationEngine.failure("Translation/model",lastFailure));}
                else if(translated==0 && verbatim>0 && verbatim==units.size())update("No translation needed. The original text is unchanged.");
                else if(translated==0)update(english+verbatim==units.size()?"This screen is already in "+targetName+".":"No text could be translated reliably.");
                else main.post(()->{if(!closed)status.setVisibility(View.GONE);});
                check();
                main.post(()->{if(!closed&&!paused){localResults=translatedRegions;displayProcessing();}});
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(Exception | LinkageError e){android.util.Log.e("CircleTranslate",stage,e);update(TranslationEngine.failure(stage,e));retryNeeded=true;}
            catch(OutOfMemoryError e){update("Not enough memory for translation. Close CTS and try a smaller screen.");retryNeeded=true;}
            finally {if(identifierLifetime!=null)identifierLifetime.closeAndAwait();else if(identifier!=null)identifier.close();for(Map.Entry<String,Translator> entry:clients.entrySet()){TranslationEngine.TaskLease lifetime=clientLifetimes.get(entry.getKey());if(lifetime!=null)lifetime.closeAndAwait();else entry.getValue().close();}markWorkerRetired();final boolean interrupted=Thread.currentThread().isInterrupted();main.post(()->workerFinished(interrupted));}
        }
    }

    static float score(Text.Line b,int script) {
        String s=b.getText(); int matching=0, letters=0;
        for(int i=0;i<s.length();i++){
            char c=s.charAt(i);if(!Character.isLetter(c))continue;letters++;
            boolean han=c>=0x3400&&c<=0x9fff, kana=c>=0x3040&&c<=0x30ff, hangul=c>=0xac00&&c<=0xd7af, deva=c>=0x900&&c<=0x97f;
            if(script==0&&!han&&!kana&&!hangul&&!deva || script==1&&han || script==2&&deva || script==3&&(han||kana) || script==4&&hangul)matching++;
        }
        if(letters==0 || matching==0)return -1;
        float confidence=b.getConfidence();
        if(Float.isNaN(confidence))confidence=0;
        return confidence+0.5f*matching/letters+(script==0?0:0.25f);
    }
    static List<Region> copyRegions(List<Region> source){List<Region> copy=new ArrayList<>(source.size());for(Region r:source)copy.add(new Region(r));return copy;}
    static float overlap(Rect a,Rect b){
        int width=Math.min(a.right,b.right)-Math.max(a.left,b.left);
        int height=Math.min(a.bottom,b.bottom)-Math.max(a.top,b.top);
        if(width<=0 || height<=0)return 0;
        return width*(float)height/Math.min(a.width()*(float)a.height(),b.width()*(float)b.height());
    }
    static int dp(Context c,int n){return Math.round(c.getResources().getDisplayMetrics().density*n);}
    static Button button(Context c,String text){Button b=new Button(c);b.setText(text);b.setTextColor(ThemeSupport.text(c));b.setTextSize(12);b.setMinWidth(0);b.setMinimumWidth(0);b.setPadding(4,0,4,0);b.setAllCaps(false);b.setBackgroundColor(Color.TRANSPARENT);return b;}

    static String fullTranslationText(Context context,Region region){
        String translated=region.translated==null?"":region.translated;
        return region.layout==null&&region.diagnostics!=null&&TranslationFitDiagnostics.enabled(context)?translated+"\n\n"+region.diagnostics.report():translated;
    }

    static final class RegionScratch {
        final int[] bins=new int[4096];
        final long[] red=new long[4096],green=new long[4096],blue=new long[4096];
        // Only occupied color bins need clearing between regions.
        final int[] used=new int[4096];int usedCount;
        final Typeface typeface=Typeface.create("sans-serif",Typeface.NORMAL);
        final TranslationRegionExpansion.Scratch expansion=new TranslationRegionExpansion.Scratch();
        void reset(){
            for(int i=0;i<usedCount;i++){int key=used[i];bins[key]=0;red[key]=green[key]=blue[key]=0;}
            usedCount=0;
        }
    }
    static boolean prepareRegion(Bitmap image,Region r,RegionScratch scratch) {
        // Use the dominant edge colour to cover original glyphs without a generic opaque card.
        scratch.reset();
        int[] bins=scratch.bins;long[] red=scratch.red,green=scratch.green,blue=scratch.blue;
        Rect b=r.box;int step=Math.max(1,Math.min(b.width(),b.height())/20);
        for(int y=Math.max(0,b.top-2);y<Math.min(image.getHeight(),b.bottom+2);y+=step)
            for(int x=Math.max(0,b.left-2);x<Math.min(image.getWidth(),b.right+2);x+=step){
                if(y>b.top+3 && y<b.bottom-3 && x>b.left+3 && x<b.right-3)continue;
                int c=image.getPixel(x,y),rr=Color.red(c),gg=Color.green(c),bb=Color.blue(c),key=(rr>>4)<<8|(gg>>4)<<4|(bb>>4);
                if(bins[key]==0)scratch.used[scratch.usedCount++]=key;
                bins[key]++;red[key]+=rr;green[key]+=gg;blue[key]+=bb;
            }
        int best=0;
        for(int i=0;i<scratch.usedCount;i++){
            int key=scratch.used[i];
            // Match the original full scan's lowest-color-key tie breaking.
            if(bins[key]>bins[best] || bins[key]==bins[best] && key<best)best=key;
        }
        r.background=bins[best]==0?Color.WHITE:Color.rgb((int)(red[best]/bins[best]),(int)(green[best]/bins[best]),(int)(blue[best]/bins[best]));
        double luminance=0.2126*Color.red(r.background)+0.7152*Color.green(r.background)+0.0722*Color.blue(r.background);
        r.foreground=luminance>145?Color.rgb(20,20,20):Color.WHITE;
        TextPaint p=new TextPaint(Paint.ANTI_ALIAS_FLAG);p.setColor(r.foreground);p.setTypeface(scratch.typeface);
        if(r.diagnostics!=null){r.diagnostics.region(r);r.diagnostics.image(image.getWidth(),image.getHeight());}
        TranslationTextFit.Result fit=TranslationTextFit.fit(r.original,r.translated,p,b,r.height,r.diagnostics);
        r.layout=fit==null?null:fit.layout;r.inkTop=fit==null?0:fit.inkTop;r.inkHeight=fit==null?0:fit.inkHeight;
        return r.translated!=null&&!r.translated.trim().isEmpty()&&!b.isEmpty();
    }
    static boolean prepareExpandedRegion(Bitmap image,Region r,RegionScratch scratch,List<Rect> sources,int index,List<Rect> painted){
        boolean valid=prepareRegion(image,r,scratch);
        if(valid&&r.layout==null){Rect original=new Rect(r.box);int budgetBefore=scratch.expansion.remaining;Rect available=TranslationRegionExpansion.available(image,original,r.height,r.background,sources,index,painted,scratch.expansion);
            if(r.diagnostics!=null)r.diagnostics.expansion(available,budgetBefore,scratch.expansion.remaining);
            if(!available.equals(original))for(Rect candidate:new Rect[]{new Rect(original.left,available.top,original.right,available.bottom),available}){Region expanded=new Region(r);expanded.translated=r.translated;expanded.box=candidate;
                if(prepareRegion(image,expanded,scratch)&&expanded.layout!=null){int height=Math.max(original.height(),(int)Math.ceil(expanded.inkHeight));int top=Math.max(Math.max(candidate.top,original.bottom-height),Math.min(Math.min(original.top,candidate.bottom-height),original.centerY()-height/2));r.box=new Rect(candidate.left,top,candidate.right,top+height);r.background=expanded.background;r.foreground=expanded.foreground;r.layout=expanded.layout;r.inkTop=expanded.inkTop;r.inkHeight=expanded.inkHeight;break;}
            }
        }
        if(valid&&r.layout!=null)painted.add(new Rect(r.box));return valid;
    }

    static final class Overlay extends View {
        final Bitmap image;final CaptureZoomTransform zoom;final CapturePinchGesture pinch=new CapturePinchGesture();
        Region pendingFullTranslation;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        final ScreenProcessingEffects effects;final RectF backgroundBounds=new RectF();java.util.function.Consumer<Region> fullTranslation;
        final List<Region> regions=new ArrayList<>();boolean original;Locale selectionLocale=Locale.ENGLISH;
        final List<Region> selectionOrder=new ArrayList<>();
        final Map<Region,Integer> offsets=new IdentityHashMap<>();
        String selectionText="";int start=-1,end=-1,drag,bubbleAction=-1;boolean copying,newSelection;float downX,downY;
        final java.text.BreakIterator characters=java.text.BreakIterator.getCharacterInstance(Locale.ROOT);
        final CaptureDockSwipeGesture bubbleSwipe;
        boolean bubbleGesture;
        final RectF copyBubble=new RectF();final PointF firstHandle=new PointF(),lastHandle=new PointF();
        CaptureToolbarPosition toolbarPosition;View toolbarDock;
        final Path selectionPath=new Path();
        final Typeface copyTypeface=Typeface.create("sans-serif",Typeface.BOLD);
        java.util.function.Consumer<String> search;
        final List<Region> findOriginals=new ArrayList<>();final List<FindMatch> findMatches=new ArrayList<>();String findQuery="";int findIndex=-1;Runnable findChanged;
        static final class FindMatch {final Region region;final int start,end;final StaticLayout layout;final List<Rect> boxes;FindMatch(Region r,int start,int end,StaticLayout layout,List<Rect> boxes){region=r;this.start=start;this.end=end;this.layout=layout;this.boxes=boxes;}}
        Overlay(Context c,Bitmap b){super(c);bubbleSwipe=new CaptureDockSwipeGesture(android.view.ViewConfiguration.get(c).getScaledTouchSlop(),dp(c,48));image=b;zoom=new CaptureZoomTransform(b.getWidth(),b.getHeight());effects=new ScreenProcessingEffects(this);backgroundBounds.set(0,0,b.getWidth(),b.getHeight());search=selected->SearchSupport.open(c,selected);setContentDescription("Translated screen. Tap a word and drag the selection handles to copy or search text. Use Find to locate words.");}
        boolean hasPaintedTranslation(){for(Region r:regions)if(r.layout!=null)return true;return false;}
        final RectF displayBounds=new RectF();
        RectF captureDisplayBounds(){float s=scale();displayBounds.set(dx(),dy(),dx()+image.getWidth()*s,dy()+image.getHeight()*s);return displayBounds;}
        int unpaintedRegionCount(){
            int count=0;for(Region r:regions)if(r.layout==null)count++;return count;
        }
        Bitmap renderedImage(){
            if(original||image.isRecycled()||!hasPaintedTranslation())throw new IllegalStateException("No painted translation");
            Bitmap rendered=Bitmap.createBitmap(image.getWidth(),image.getHeight(),Bitmap.Config.ARGB_8888);
            try{
                Canvas output=new Canvas(rendered);Paint exportPaint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
                output.drawBitmap(image,0,0,exportPaint);
                for(Region r:regions)if(r.layout!=null){
                    exportPaint.setColor(r.background);output.drawRect(r.box,exportPaint);
                    output.save();output.clipRect(r.box);output.translate(r.box.left,textTop(r));r.layout.draw(output);output.restore();
                }
                return rendered;
            }catch(Error|RuntimeException failure){rendered.recycle();throw failure;}
        }
        void setFindOriginals(List<Region> source){findOriginals.clear();findOriginals.addAll(source);refreshFind();}
        void find(String query){findQuery=query==null?"":query;findIndex=-1;refreshFind();}
        void moveFind(int direction){if(findMatches.isEmpty())return;findIndex=(findIndex+direction+findMatches.size())%findMatches.size();invalidate();if(findChanged!=null)findChanged.run();}
        void refreshFind(){
            findMatches.clear();
            if(!findQuery.trim().isEmpty()) {
                List<Region> displayed=new ArrayList<>(findOriginals);
                if(!original) {
                    for(Iterator<Region> it=displayed.iterator();it.hasNext();) {
                        Region source=it.next();boolean covered=false;
                        for(Region translated:regions)if(translated.layout!=null&&overlap(source.box,translated.box)>.8f){covered=true;break;}
                        if(covered)it.remove();
                    }
                    for(Region translated:regions)if(translated.layout!=null)displayed.add(translated);
                }
                Collections.sort(displayed,(a,b)->a.box.top==b.box.top?Integer.compare(a.box.left,b.box.left):Integer.compare(a.box.top,b.box.top));
                for(Region r:displayed) {
                    boolean replacement=!original && regions.contains(r);String text=replacement?r.translated:r.original;
                    List<FindText.Match> matches=FindText.matches(text,findQuery);if(matches.isEmpty())continue;
                    for(FindText.Match match:matches) {
                        List<Rect> boxes=new ArrayList<>();
                        if(!replacement)for(Region.WordBox word:r.words)if(word.end>match.start&&word.start<match.end)boxes.add(word.box);
                        if(replacement||!boxes.isEmpty())findMatches.add(new FindMatch(r,match.start,match.end,replacement?r.layout:null,boxes));
                    }
                }
            }
            findIndex=findMatches.isEmpty()?-1:Math.max(0,Math.min(findIndex,findMatches.size()-1));invalidate();if(findChanged!=null)findChanged.run();
        }
        void drawFind(Canvas c){
            for(int i=0;i<findMatches.size();i++) {
                FindMatch match=findMatches.get(i);Region r=match.region;paint.setColor((ThemeSupport.accent(getContext())&0xffffff)|(i==findIndex?0x88000000:0x44000000));
                if(match.layout==null){for(Rect word:match.boxes)c.drawRect(word,paint);continue;}
                selectionPath.reset();match.layout.getSelectionPath(match.start,match.end,selectionPath);
                c.save();c.clipRect(r.box);c.translate(r.box.left,textTop(r));c.drawPath(selectionPath,paint);c.restore();
            }
        }
        List<Region> ordered(){List<Region> out=new ArrayList<>();for(Region r:regions)if(r.layout!=null)out.add(r);Collections.sort(out,(a,b)->a.box.top==b.box.top?Integer.compare(a.box.left,b.box.left):Integer.compare(a.box.top,b.box.top));return out;}
        @Override protected void onSizeChanged(int w,int h,int oldw,int oldh){bubbleSwipe.cancel();bubbleGesture=false;pinch.interrupt();pendingFullTranslation=null;copying=false;newSelection=false;clearSelection();zoom.resize(w,h);invalidate();}
        float scale(){return zoom.getScale();}
        float dx(){return zoom.getLeft();}
        float dy(){return zoom.getTop();}
        float textTop(Region r){return r.box.top+Math.max(0,(r.box.height()-r.inkHeight)/2f)-r.inkTop;}
        void clearSelection(){start=end=-1;drag=0;bubbleAction=-1;copyBubble.setEmpty();invalidate();}
        void snapshot(){snapshot(ordered());}
        void snapshot(List<Region> local){selectionOrder.clear();selectionOrder.addAll(local);offsets.clear();StringBuilder b=new StringBuilder();for(Region r:selectionOrder){if(b.length()>0)b.append('\n');offsets.put(r,b.length());b.append(r.translated);}selectionText=b.toString();characters.setText(selectionText);}
        // Dragging past the other handle must leave one whole character, not one UTF-16 unit.
        void moveSelectionHandle(int position){
            if(drag==1){
                int edge=Math.max(0,Math.min(position,end-1));
                start=characters.isBoundary(edge)?edge:characters.preceding(edge);
            }else if(drag==2){
                int edge=Math.min(selectionText.length(),Math.max(start+1,position));
                end=characters.isBoundary(edge)?edge:characters.following(edge);
            }
        }
        void snapshot(Region anchor){
            List<Region> all=ordered();List<RectF> geometry=new ArrayList<>(all.size());
            for(Region r:all){float height=Math.max(1,Math.min(r.box.height(),r.height));geometry.add(new RectF(r.box.left,r.box.top,r.box.right,r.box.top+height));}
            int tapped=all.indexOf(anchor);List<Region> local=new ArrayList<>();
            for(List<Integer> group:CopySelection.groups(geometry))if(group.contains(tapped)){for(int index:group)local.add(all.get(index));break;}
            if(local.isEmpty())local.add(anchor);snapshot(local);
        }
        int offsetAt(Region r,float x,float y){int line=r.layout.getLineForVertical((int)(y-textTop(r)));return Math.min(r.translated.length(),r.layout.getOffsetForHorizontal(line,x-r.box.left));}
        Region nearest(float x,float y,boolean requireInside){Region best=null;float distance=Float.MAX_VALUE;for(Region r:selectionOrder){if(r.box.contains((int)x,(int)y))return r;if(requireInside)continue;float xx=Math.max(r.box.left,Math.min(x,r.box.right)),yy=Math.max(r.box.top,Math.min(y,r.box.bottom));float d=(x-xx)*(x-xx)+(y-yy)*(y-yy);if(d<distance){distance=d;best=r;}}return best;}
        void handle(int offset,boolean isEnd,PointF out){
            Region chosen=null;int local=0;
            for(Region r:selectionOrder){int base=offsets.get(r);if(offset>=base && offset<=base+r.translated.length()){chosen=r;local=offset-base;break;}}
            if(chosen==null){out.set(0,0);return;}
            int line=chosen.layout.getLineForOffset(Math.max(0,isEnd?local-1:local));
            float x=local==chosen.layout.getLineEnd(line)?chosen.layout.getLineRight(line):chosen.layout.getPrimaryHorizontal(local);
            out.set(dx()+(chosen.box.left+x)*scale(),dy()+(textTop(chosen)+chosen.layout.getLineBottom(line))*scale());
        }
        boolean near(PointF h,float x,float y){float radius=dp(getContext(),28);return Math.hypot(x-h.x,y-(h.y+dp(getContext(),8)))<=radius;}
        int bubbleActionAt(float x){return Math.min(2,Math.max(0,(int)((x-copyBubble.left)*3/copyBubble.width())));}
        Region selectionRegion(){for(Region region:selectionOrder){Integer offset=offsets.get(region);if(offset!=null&&start>=offset&&start<offset+region.translated.length())return region;}return null;}
        public boolean onTouchEvent(MotionEvent e){
            // A gesture that began on the selection bubble belongs to its controls, not the image.
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN){
                bubbleGesture=!original&&start>=0&&copyBubble.contains(e.getX(),e.getY());
                if(bubbleGesture)bubbleSwipe.begin(e.getRawX(),e.getRawY());
            }
            if(bubbleGesture){
                if(e.getPointerCount()>1)bubbleSwipe.block();
                if(e.getActionMasked()==MotionEvent.ACTION_MOVE||e.getActionMasked()==MotionEvent.ACTION_UP)
                    bubbleSwipe.move(e.getRawX(),e.getRawY());
                if(bubbleSwipe.getConsumed()){
                    copying=false;bubbleAction=-1;drag=0;pendingFullTranslation=null;
                    if(e.getActionMasked()==MotionEvent.ACTION_UP){
                        Boolean edge=bubbleSwipe.finish();bubbleGesture=false;
                        if(edge!=null){CaptureToolbarPosition position=toolbarPosition==null?CaptureToolbarPosition.forCapture(image):toolbarPosition;position.dock(edge);}
                        invalidate();
                    }else if(e.getActionMasked()==MotionEvent.ACTION_CANCEL){bubbleSwipe.cancel();bubbleGesture=false;}
                    return true;
                }
                if(e.getActionMasked()==MotionEvent.ACTION_UP||e.getActionMasked()==MotionEvent.ACTION_CANCEL){bubbleSwipe.cancel();bubbleGesture=false;}
            }
            if(pinch.onTouchEvent(e,zoom,()->{pendingFullTranslation=null;copying=false;newSelection=false;clearSelection();
                if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(true);},this::invalidate))return true;
            if(original){clearSelection();return true;}
            float x=(e.getX()-dx())/scale(),y=(e.getY()-dy())/scale();
            switch(e.getActionMasked()){
             case MotionEvent.ACTION_DOWN:
              downX=e.getX();downY=e.getY();newSelection=false;pendingFullTranslation=null;
              copying=start>=0 && copyBubble.contains(e.getX(),e.getY());if(copying){bubbleAction=bubbleActionAt(e.getX());return true;}
              if(start>=0 && near(firstHandle,e.getX(),e.getY())){drag=1;return true;}
              if(start>=0 && near(lastHandle,e.getX(),e.getY())){drag=2;return true;}
               // Defer this tap action until release so a second finger can claim zoom safely.
               for(Region region:regions)if(region.layout==null&&region.box.contains((int)x,(int)y)){clearSelection();pendingFullTranslation=region;return true;}
              snapshot();Region r=nearest(x,y,true);if(r==null){clearSelection();return true;}
              snapshot(r);
              int base=offsets.get(r),at=Math.min(Math.max(0,offsetAt(r,x,y)),Math.max(0,r.translated.length()-1));
              java.text.BreakIterator words=java.text.BreakIterator.getWordInstance(selectionLocale);words.setText(r.translated);
              int a=words.preceding(at+1),b=words.following(at);if(a<0)a=0;if(b<0)b=r.translated.length();
              start=base+a;end=base+b;drag=2;newSelection=true;invalidate();return true;
             case MotionEvent.ACTION_MOVE:
              if(pendingFullTranslation!=null&&Math.hypot(e.getX()-downX,e.getY()-downY)>=android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop())pendingFullTranslation=null;
              if(copying){if(Math.hypot(e.getX()-downX,e.getY()-downY)>=android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop())bubbleAction=-1;return true;}
              if(drag==0)return true;
              if(newSelection && Math.hypot(e.getX()-downX,e.getY()-downY)<android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop())return true;
              newSelection=false;
              Region target=nearest(x,y,false);if(target!=null){int pos=offsets.get(target)+offsetAt(target,x,y);moveSelectionHandle(pos);invalidate();}return true;
             case MotionEvent.ACTION_UP:
              if(pendingFullTranslation!=null){Region region=pendingFullTranslation;pendingFullTranslation=null;
               if(regions.contains(region)&&region.layout==null&&region.box.contains((int)x,(int)y)&&
                  Math.hypot(e.getX()-downX,e.getY()-downY)<android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop()){
                 performClick();if(fullTranslation!=null)fullTranslation.accept(region);
               }return true;}
              if(copying && Math.hypot(e.getX()-downX,e.getY()-downY)<android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop() && copyBubble.contains(e.getX(),e.getY()) && start>=0 && end>start && bubbleAction==bubbleActionAt(e.getX())){String selected=selectionText.substring(start,end);int action=bubbleAction;Region selectedRegion=selectionRegion();clearSelection();if(action==0)TextTranslation.copy(getContext(),selected);else if(action==1)search.accept(selected);else if(selectedRegion!=null&&fullTranslation!=null)fullTranslation.accept(selectedRegion);}
              copying=false;drag=0;bubbleAction=-1;performClick();invalidate();return true;
             case MotionEvent.ACTION_CANCEL:pendingFullTranslation=null;copying=false;drag=0;bubbleAction=-1;return true;
            }return true;
        }
        public boolean performClick(){super.performClick();return true;}
        void drawHandle(Canvas c,PointF h,float radius){float stem=dp(getContext(),1);c.drawRect(h.x-stem,h.y,h.x+stem,h.y+radius,paint);c.drawCircle(h.x,h.y+radius,radius,paint);}
        protected void onDraw(Canvas c){
            super.onDraw(c);float scale=scale();if(scale<=0)return;
            c.save();c.translate(dx(),dy());c.scale(scale,scale);paint.setColor(Color.WHITE);c.drawBitmap(image,null,backgroundBounds,paint);
            if(!original)for(Region r:regions)if(r.layout!=null){
                paint.setColor(r.background);c.drawRect(r.box,paint);c.save();c.clipRect(r.box);c.translate(r.box.left,textTop(r));
                Integer base=offsets.get(r);
                if(start>=0 && base!=null){int a=Math.max(0,start-base),b=Math.min(r.translated.length(),end-base);if(a<b){selectionPath.reset();r.layout.getSelectionPath(a,b,selectionPath);paint.setColor(ThemeSupport.selection(getContext()));c.drawPath(selectionPath,paint);}}
                r.layout.draw(c);c.restore();
            }
            drawFind(c);c.restore();effects.draw(c);
            if(!original && start>=0 && end>start){
                handle(start,false,firstHandle);handle(end,true,lastHandle);paint.setColor(ThemeSupport.accent(getContext()));
                float radius=dp(getContext(),7);drawHandle(c,firstHandle,radius);drawHandle(c,lastHandle,radius);
                float width=Math.min(dp(getContext(),264),CaptureToolbarDock.selectionViewportWidth(this)),height=dp(getContext(),48);
                CaptureToolbarPosition position=toolbarPosition==null?CaptureToolbarPosition.forCapture(image):toolbarPosition;
                copyBubble.set(CaptureToolbarDock.selectionBounds(this,toolbarDock,position,(int)width,(int)height));
                paint.setColor(ThemeSupport.copyGlass(getContext()));c.drawRoundRect(copyBubble,height/2,height/2,paint);
                paint.setColor(ThemeSupport.text(getContext()));paint.setTextSize(dp(getContext(),15));paint.setTypeface(copyTypeface);paint.setTextAlign(Paint.Align.CENTER);
                float baseline=copyBubble.centerY()-(paint.ascent()+paint.descent())/2;
                c.drawText("Copy",copyBubble.left+width/6,baseline,paint);c.drawText("Search",copyBubble.left+width/2,baseline,paint);c.drawText("Correct",copyBubble.left+width*5/6,baseline,paint);paint.setTextAlign(Paint.Align.LEFT);
            }else copyBubble.setEmpty();
        }
        @Override protected void onDetachedFromWindow(){bubbleSwipe.cancel();bubbleGesture=false;pinch.cancel();pendingFullTranslation=null;super.onDetachedFromWindow();}
        @Override protected void onWindowVisibilityChanged(int visibility){super.onWindowVisibilityChanged(visibility);if(effects!=null)effects.refresh();}
    }
}
