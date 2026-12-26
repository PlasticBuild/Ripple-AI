package com.plasticbuild.ripple;

import android.accessibilityservice.AccessibilityService;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import java.util.concurrent.TimeUnit;

/** A bounded local correction, using the frozen capture rather than recapturing the screen. */
final class TranslationRegionCorrection {
    final TranslationRegionEdits edits=new TranslationRegionEdits();
    private final ScreenTranslator.Session session;
    private Thread worker;
    private boolean running,waitingForPage;
    private Dialog dialog;
    private Button translate,rescan;
    private TextView detail;
    TranslationRegionCorrection(ScreenTranslator.Session session){this.session=session;}
    void cancel(){edits.cancel();if(worker!=null)worker.interrupt();Dialog old=dialog;dialog=null;if(old!=null)old.dismiss();translate=rescan=null;detail=null;}
    void reset(){cancel();edits.clear();}
    void show(ScreenTranslator.Region selected) {
        cancel();
        if(session.closed||session.paused||!session.root.isAttachedToWindow())return;
        Context context=session.hostContext.getBaseContext();
        Dialog opened=new Dialog(context,ThemeSupport.dialogTheme(context));
        if(context instanceof AccessibilityService)opened.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
        LinearLayout panel=new LinearLayout(context);panel.setOrientation(LinearLayout.VERTICAL);
        int pad=ScreenTranslator.dp(context,16);panel.setPadding(pad,pad,pad,pad);panel.setBackground(ThemeSupport.glassDrawable(context));
        LinearLayout header=new LinearLayout(context);
        header.addView(label(context,"Correct this region",18),new LinearLayout.LayoutParams(0,-2,1));
        header.addView(ThemeSupport.closeButton(context,opened::dismiss));panel.addView(header);
        ScrollView scroll=new ScrollView(context);LinearLayout content=new LinearLayout(context);content.setOrientation(LinearLayout.VERTICAL);scroll.addView(content);panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        content.addView(label(context,"Captured text",13));
        TextView original=label(context,selected.capturedText,16);original.setTextIsSelectable(true);content.addView(original);
        content.addView(label(context,"Text to translate",13));
        EditText source=new EditText(context);source.setText(selected.original);source.setTextColor(ThemeSupport.text(context));source.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE|android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);source.setMinLines(2);content.addView(source,new LinearLayout.LayoutParams(-1,-2));
        content.addView(label(context,"Translation",13));TextView translated=label(context,ScreenTranslator.fullTranslationText(context,selected),16);translated.setTextIsSelectable(true);content.addView(translated);
        detail=label(context,"Edit the recognized text or rescan this area. Only this region is translated on your device.",13);content.addView(detail);
        translate=ScreenTranslator.button(context,"Translate region");rescan=ScreenTranslator.button(context,"Rescan region");
        content.addView(translate,new LinearLayout.LayoutParams(-1,-2));content.addView(rescan,new LinearLayout.LayoutParams(-1,-2));
        ScreenTranslator.Region[] current={selected};
        translate.setOnClickListener(view->begin(opened,current,source,translated,false));
        rescan.setOnClickListener(view->begin(opened,current,source,translated,true));
        NativeAppFontBinding.bind(panel);opened.setContentView(panel);dialog=opened;
        opened.setOnDismissListener(ignored->{if(dialog==opened){dialog=null;edits.cancel();if(worker!=null)worker.interrupt();translate=rescan=null;detail=null;}});
        opened.show();WindowManager.LayoutParams attributes=opened.getWindow().getAttributes();attributes.width=Math.max(ScreenTranslator.dp(context,220),context.getResources().getDisplayMetrics().widthPixels-ScreenTranslator.dp(context,32));attributes.height=(int)(context.getResources().getDisplayMetrics().heightPixels*.8f);opened.getWindow().setAttributes(attributes);opened.getWindow().setBackgroundDrawableResource(android.R.color.transparent);opened.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);WindowBackdropBlur.install(opened.getWindow());refreshControls();
    }
    private static TextView label(Context context,String value,int size){TextView text=new TextView(context);text.setText(value==null?"":value);text.setTextSize(size);text.setTextColor(ThemeSupport.text(context));int pad=ScreenTranslator.dp(context,5);text.setPadding(0,pad,0,pad);return text;}
    void refreshControls(){if(translate!=null)translate.setEnabled(!running&&!session.busy);if(rescan!=null)rescan.setEnabled(!running&&!session.busy);if(!running&&detail!=null){if(session.busy){waitingForPage=true;detail.setText("Screen translation is finishing. You can compare the text now; region correction will be available afterward.");}else if(waitingForPage){waitingForPage=false;detail.setText("Edit the recognized text or rescan this area. Only this region is translated on your device.");}}}
    private void check(TranslationRegionEdits.Ticket ticket)throws InterruptedException{if(Thread.currentThread().isInterrupted()||session.closed||session.paused||!edits.current(ticket))throw new InterruptedException();}
    private void progress(Dialog owner,TranslationRegionEdits.Ticket ticket,String text){session.main.post(()->{if(dialog==owner&&edits.current(ticket)&&detail!=null)detail.setText(text);});}
    private void begin(Dialog owner,ScreenTranslator.Region[] current,EditText source,TextView translated,boolean rescanOnly) {
        if(running||session.busy)return;
        String edited=source.getText().toString().trim();if(!rescanOnly&&edited.isEmpty()){source.setError("Enter the text to translate.");return;}
        TranslationRegionEdits.Ticket ticket=edits.begin(current[0]);if(ticket==null){owner.dismiss();return;}
        Context app=session.hostContext.getBaseContext().getApplicationContext();
        running=true;source.setEnabled(false);refreshControls();if(detail!=null)detail.setText(rescanOnly?"Reading this region\u2026":"Translating this region\u2026");
        worker=new Thread(()->{
            ScreenTranslator.Region result=null;String error=null;
            try {
                check(ticket);TranslationEngine.initialize(app);
                String text=rescanOnly?rescan(app,ticket):edited;check(ticket);
                LocalTranslationText selection=new LocalTranslationText(text);
                String language=selection.hasWords()?ticket.source:ticket.target;
                if("auto".equals(language)){
                    LanguageIdentifier identifier=LanguageIdentification.getClient(new LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.01f).build());TranslationEngine.TaskLease lifetime=new TranslationEngine.TaskLease(null,identifier::close);
                    String sample=selection.detectionText();
                    try{language=TranslationLanguages.resolve(Tasks.await(lifetime.track(identifier.identifyPossibleLanguages(sample)),20,TimeUnit.SECONDS),sample);}finally{lifetime.closeAndAwait();}
                }
                check(ticket);language=TranslateLanguage.fromLanguageTag(language);
                if(language==null)throw new IllegalStateException("Choose an input language, then try this region again.");
                String answer=text;
                if(!language.equals(ticket.target)){
                    Translator client=TranslationEngine.prepare(app,language,ticket.target,message->progress(owner,ticket,message));
                    TranslationEngine.TaskLease lifetime=new TranslationEngine.TaskLease(null,client::close);
                    try{check(ticket);answer=TranslationEngine.translate(selection,client,lifetime,30);}finally{lifetime.closeAndAwait();}
                }
                check(ticket);if(answer==null||answer.trim().isEmpty())throw new IllegalStateException("No translation was returned. Your existing region is unchanged.");
                result=new ScreenTranslator.Region(ticket.selected);result.original=text;result.words.clear();result.diagnostics=null;result.translated=answer;result.language=language;
                ScreenTranslator.prepareRegion(session.bitmap,result,new ScreenTranslator.RegionScratch());check(ticket);
            }catch(InterruptedException ignored){Thread.currentThread().interrupt();error="Correction stopped. Your existing region is unchanged.";}
            catch(Exception|LinkageError failure){error=TranslationEngine.failure("Region correction",failure);}
            catch(OutOfMemoryError failure){error="Not enough memory to rescan this region. Your existing translation is unchanged.";}
            finally{
                final ScreenTranslator.Region completed=result;final String failure=error;
                session.main.post(()->{
                    running=false;worker=null;refreshControls();
                    if(dialog!=owner||session.closed||session.paused||!edits.current(ticket))return;
                    source.setEnabled(true);
                    if(completed!=null&&edits.accept(ticket,completed)){
                        current[0]=completed;source.setText(completed.original);translated.setText(ScreenTranslator.fullTranslationText(app,completed));session.refreshCorrectedRegions();
                        if(detail!=null)detail.setText(completed.layout==null?"Updated. Read the full translation here; the original image remains visible because the text needs more room.":"Updated this region. Other translations are unchanged.");
                    }else if(failure!=null&&detail!=null)detail.setText(failure);
                });
            }
        },"circle-region-correction");
        try{worker.start();}catch(RuntimeException|Error failure){worker=null;running=false;source.setEnabled(true);refreshControls();edits.cancel();Toast.makeText(app,"Could not start region correction.",Toast.LENGTH_LONG).show();}
    }
    private String rescan(Context context,TranslationRegionEdits.Ticket ticket)throws Exception {
        Rect bounds=TranslationRegionEdits.cropBounds(ticket,session.bitmap.getWidth(),session.bitmap.getHeight());
        Bitmap crop=Bitmap.createBitmap(session.bitmap,bounds.left,bounds.top,bounds.width(),bounds.height());
        try {
            ScreenOcr candidates=new ScreenOcr();InputImage image=InputImage.fromBitmap(crop,0);
            for(int script=0;script<5;script++){
                check(ticket);TextRecognizer reader;
                switch(script){case 1:reader=TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());break;case 2:reader=TextRecognition.getClient(new DevanagariTextRecognizerOptions.Builder().build());break;case 3:reader=TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());break;case 4:reader=TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());break;default:reader=TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);}
                TranslationEngine.TaskLease lifetime=new TranslationEngine.TaskLease(new Object[]{crop,image},reader::close);
                try{candidates.add(Tasks.await(lifetime.track(reader.process(image)),45,TimeUnit.SECONDS),script,crop.getWidth(),crop.getHeight());}finally{lifetime.closeAndAwait();}
            }
            check(ticket);
            if(!OcrProfiles.FAST.equals(OcrProfiles.selected(context)))candidates.addExpanded(ExpandedOcr.read(context,crop),crop.getWidth(),crop.getHeight());
            check(ticket);candidates.recover(crop,()->check(ticket));StringBuilder text=new StringBuilder();
            for(ScreenOcr.Line line:candidates.lines()){if(text.length()>0)text.append('\n');text.append(line.text);}
            if(text.toString().trim().isEmpty())throw new IllegalStateException("No text was found in this area. Edit the captured text instead.");
            return text.toString();
        }finally{if(crop!=session.bitmap)crop.recycle();}
    }
}

