package com.plasticbuild.ripple;

import android.content.Context;
import android.graphics.Rect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Ephemeral numeric metadata shown only in a failed region's debug-only fallback. No journal/export. */
final class TranslationFitDiagnostics {
    enum Origin { LOCAL_OCR, LOCAL_AI_TEXT }
    enum Reason { INVALID_INPUT, LINE_WIDTH, LEFT_INK, RIGHT_INK, EMPTY_INK, INK_HEIGHT, FIT }
    private static final int MAX_SOURCES=40,MAX_FITS=3,MAX_REPORT=8192;
    private static final class Source {
        final int ordinal,block,script,chars,lines,words,min,median,max;final Rect box;final float height;int unit=-1,group=-1;
        Source(int ordinal,ScreenTranslator.Region r){
            this.ordinal=ordinal;block=r.block;script=r.script;box=new Rect(r.box);height=r.height;chars=r.original==null?0:r.original.length();
            int count=chars==0?0:1;if(r.original!=null)for(int i=0;i<r.original.length();i++)if(r.original.charAt(i)=='\n')count++;lines=count;
            List<Integer> heights=new ArrayList<>();
            for(ScreenTranslator.Region.WordBox word:r.words)if(word.box.height()>0)heights.add(word.box.height());
            Collections.sort(heights);words=heights.size();min=words==0?0:heights.get(0);median=words==0?0:heights.get(words/2);max=words==0?0:heights.get(words-1);
        }
    }
    private static final class Fit {
        final Rect box;final float height,originalInk,low,high;
        float size,width,left,right;int lines,top,bottom;Reason reason=Reason.INVALID_INPUT;
        Fit(Rect box,float height,float originalInk,float low,float high){this.box=new Rect(box);this.height=height;this.originalInk=originalInk;this.low=low;this.high=high;}
    }
    private final List<Source> sources=new ArrayList<>();
    private final Origin origin;
    private ScreenOcr.Diagnostics recognition;
    private List<Source> page=sources;
    private final List<Fit> fits=new ArrayList<>();
    private Fit current;
    private Rect originalBox,available;
    private int originalChars,requestChars,translatedChars,translatedLines,budgetBefore,budgetAfter,imageWidth,imageHeight,pageRows,groupId=-1,unitIndex=-1,groupCount,unitCount;

    static boolean enabled(Context context){
        DebugDiagnostics.INSTANCE.initialize(context);
        DiagnosticStatus status=DebugDiagnostics.INSTANCE.getStatus().getValue();
        return status.getEnabled()&&status.getRecording()&&!status.getPrivateBlocked();
    }
    private TranslationFitDiagnostics(Origin origin){this.origin=origin;}
    static TranslationFitDiagnostics source(int ordinal,ScreenTranslator.Region r,Origin origin){
        TranslationFitDiagnostics value=new TranslationFitDiagnostics(origin);value.sources.add(new Source(ordinal,r));value.pageRows=1;return value;
    }
    static void attach(List<ScreenTranslator.Region> rows,Origin origin){
        attach(rows,origin,null);
    }
    static void attach(List<ScreenTranslator.Region> rows,Origin origin,ScreenOcr.Diagnostics recognition){
        List<Source> page=new ArrayList<>();
        for(int i=0;i<rows.size();i++){
            ScreenTranslator.Region row=rows.get(i);row.diagnostics=i<MAX_SOURCES?source(i,row,origin):null;
            if(row.diagnostics!=null)page.add(row.diagnostics.sources.get(0));
        }
        for(ScreenTranslator.Region row:rows)if(row.diagnostics!=null){row.diagnostics.page=page;row.diagnostics.pageRows=rows.size();row.diagnostics.recognition=recognition;}
    }
    static void units(List<ScreenTranslator.Region> units){
        for(int i=0;i<units.size();i++)if(units.get(i).diagnostics!=null)
            for(Source source:units.get(i).diagnostics.sources)source.unit=i;
    }
    static TranslationFitDiagnostics group(List<ScreenTranslator.Region> parts){
        TranslationFitDiagnostics value=null;
        for(ScreenTranslator.Region part:parts)if(part.diagnostics!=null){
            if(value==null){value=new TranslationFitDiagnostics(part.diagnostics.origin);value.page=part.diagnostics.page;value.pageRows=part.diagnostics.pageRows;value.recognition=part.diagnostics.recognition;}
            for(Source source:part.diagnostics.sources)if(value.sources.size()<MAX_SOURCES)value.sources.add(source);
        }
        return value;
    }
    void region(ScreenTranslator.Region r){
        if(originalBox!=null)return;
        originalBox=new Rect(r.box);originalChars=r.original==null?0:r.original.length();requestChars=ScreenTranslationPlan.translationText(r.original).length();translatedChars=r.translated==null?0:r.translated.length();
        translatedLines=translatedChars==0?0:1;if(r.translated!=null)for(int i=0;i<r.translated.length();i++)if(r.translated.charAt(i)=='\n')translatedLines++;
    }
    void beginFit(Rect box,float height,float originalInk,float low,float high){
        current=new Fit(box,height,originalInk,low,high);if(fits.size()<MAX_FITS)fits.add(current);
    }
    void measured(float size,int lines,float width,float left,float right,int top,int bottom,Reason reason){
        if(current==null)return;
        current.size=size;current.lines=lines;current.width=width;current.left=left;current.right=right;current.top=top;current.bottom=bottom;current.reason=reason;
    }
    void expansion(Rect box,int before,int after){available=new Rect(box);budgetBefore=before;budgetAfter=after;}
    void image(int width,int height){imageWidth=width;imageHeight=height;}
    void group(int id,int unit,int groups,int units){groupId=id;unitIndex=unit;groupCount=groups;unitCount=units;for(Source source:sources)source.group=id;}
    String report(){
        StringBuilder text=new StringBuilder("Developer fit details (numeric only)\n");
        text.append("Origin: ").append(origin.name()).append('\n');
        text.append("Image: ").append(imageWidth).append('x').append(imageHeight).append("; page rows: ").append(pageRows).append(" (recorded ").append(page.size()).append("); group/unit ").append(groupId).append('/').append(unitIndex)
            .append("; group/unit counts ").append(groupCount).append('/').append(unitCount).append("; group source rows: ").append(sources.size()).append("; source/request characters: ").append(originalChars).append('/').append(requestChars)
            .append("; translated characters/lines: ").append(translatedChars).append('/').append(translatedLines).append('\n');
        text.append("Original box ").append(rect(originalBox));
        if(available!=null)text.append("; available ").append(rect(available)).append("; scan budget ").append(budgetBefore).append(" -> ").append(budgetAfter);
        text.append('\n');
        for(int i=0;i<fits.size();i++){
            Fit fit=fits.get(i);text.append("Fit ").append(i).append(" box ").append(rect(fit.box)).append("; source/ink height ")
                .append(number(fit.height)).append('/').append(number(fit.originalInk)).append("; font min/max/tested ")
                .append(number(fit.low)).append('/').append(number(fit.high)).append('/').append(number(fit.size))
                .append("; lines ").append(fit.lines).append("; max width ").append(number(fit.width))
                .append("; ink left/right/top/bottom ").append(number(fit.left)).append('/').append(number(fit.right)).append('/')
                .append(fit.top).append('/').append(fit.bottom).append("; result ").append(fit.reason.name()).append('\n');
        }
        for(Source source:page){
            text.append("Row ").append(source.ordinal).append(" block/script ").append(source.block).append('/').append(source.script)
                .append("; unit/group ").append(source.unit).append('/').append(source.group).append("; box ").append(rect(source.box)).append("; height ").append(number(source.height))
                .append("; chars/lines ").append(source.chars).append('/').append(source.lines).append("; words ").append(source.words)
                .append("; word heights min/median/max ").append(source.min).append('/').append(source.median).append('/').append(source.max).append('\n');
        }
        if(origin==Origin.LOCAL_OCR)text.append(recognition==null?"OCR candidate metadata unavailable (scan predates debug recording).\n":recognition.report(originalBox,fits.isEmpty()?1:fits.get(0).height));
        return text.length()>MAX_REPORT?text.substring(0,MAX_REPORT):text.toString();
    }
    private static String rect(Rect r){return r==null?"unavailable":r.left+","+r.top+","+r.right+","+r.bottom;}
    private static String number(float value){return Float.isFinite(value)?String.format(Locale.ROOT,"%.2f",value):"unavailable";}
}
