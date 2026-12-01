package com.plasticbuild.ripple;

import android.graphics.Rect;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

/** Build 61 measures painted glyph bounds, retaining readable text when the box is too small. */
final class TranslationTextFit {
    static final class Result {
        final StaticLayout layout; final float inkTop,inkHeight;
        Result(StaticLayout layout,float inkTop,float inkHeight){this.layout=layout;this.inkTop=inkTop;this.inkHeight=inkHeight;}
    }
    static Result fit(String original,String translated,TextPaint paint,Rect box,float sourceHeight){
        return fit(original,translated,paint,box,sourceHeight,null);
    }
    static Result fit(String original,String translated,TextPaint paint,Rect box,float sourceHeight,TranslationFitDiagnostics diagnostics){
        if(original==null||translated==null||translated.trim().isEmpty()||box.isEmpty()||!Float.isFinite(sourceHeight)||sourceHeight<=0){
            if(diagnostics!=null){diagnostics.beginFit(box,sourceHeight,0,0,0);diagnostics.measured(0,0,0,0,0,0,0,TranslationFitDiagnostics.Reason.INVALID_INPUT);}return null;
        }
        TextPaint measure=new TextPaint(paint);measure.setTextSize(32f);Rect ink=new Rect();
        measure.getTextBounds(original,0,original.length(),ink);
        float high=Math.max(2f,Math.min(sourceHeight*2f,ink.height()>0?32f*sourceHeight/ink.height():sourceHeight));
        // English may need more lines than the source. Keep at least60% of
        // its measured font size and12 image pixels; never shrink already tiny text.
        float low=Math.min(high,Math.max(12f,.6f*high));
        if(diagnostics!=null)diagnostics.beginFit(box,sourceHeight,ink.height(),low,high);
        if(atSize(translated,paint,box,low,diagnostics)==null)return null;
        Result full=atSize(translated,paint,box,high,diagnostics);if(full!=null)return full;
        for(int i=0;i<14;i++){float size=(low+high)/2f;if(atSize(translated,paint,box,size)==null)high=size;else low=size;}
        return atSize(translated,paint,box,low,diagnostics);
    }
    static Result atSize(String text,TextPaint paint,Rect box,float size){
        return atSize(text,paint,box,size,null);
    }
    private static Result atSize(String text,TextPaint paint,Rect box,float size,TranslationFitDiagnostics diagnostics){
        TextPaint sized=new TextPaint(paint);sized.setTextSize(size);
        StaticLayout layout=StaticLayout.Builder.obtain(text,0,text.length(),sized,box.width())
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
            .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY).build();
        Rect ink=new Rect();int top=Integer.MAX_VALUE,bottom=Integer.MIN_VALUE;float width=0,left=0,right=0;
        for(int line=0;line<layout.getLineCount();line++){
            width=Math.max(width,layout.getLineWidth(line));
            if(layout.getLineWidth(line)>box.width()+.5f){trace(diagnostics,size,layout,width,left,right,top,bottom,TranslationFitDiagnostics.Reason.LINE_WIDTH);return null;}
            int start=layout.getLineStart(line),end=layout.getLineEnd(line);
            while(end>start&&Character.isWhitespace(text.charAt(end-1)))end--;
            if(start==end)continue;
            sized.getTextBounds(text,start,end,ink);if(ink.isEmpty())continue;
            left=Math.min(left,layout.getLineLeft(line)+ink.left);right=Math.max(right,layout.getLineLeft(line)+ink.right);
            if(layout.getLineLeft(line)+ink.left<-.5f){trace(diagnostics,size,layout,width,left,right,top,bottom,TranslationFitDiagnostics.Reason.LEFT_INK);return null;}
            if(layout.getLineLeft(line)+ink.right>box.width()+.5f){trace(diagnostics,size,layout,width,left,right,top,bottom,TranslationFitDiagnostics.Reason.RIGHT_INK);return null;}
            top=Math.min(top,layout.getLineBaseline(line)+ink.top);bottom=Math.max(bottom,layout.getLineBaseline(line)+ink.bottom);
        }
        if(top==Integer.MAX_VALUE||bottom<=top){trace(diagnostics,size,layout,width,left,right,top,bottom,TranslationFitDiagnostics.Reason.EMPTY_INK);return null;}
        if(bottom-top>box.height()){trace(diagnostics,size,layout,width,left,right,top,bottom,TranslationFitDiagnostics.Reason.INK_HEIGHT);return null;}
        trace(diagnostics,size,layout,width,left,right,top,bottom,TranslationFitDiagnostics.Reason.FIT);
        return new Result(layout,top,bottom-top);
    }
    private static void trace(TranslationFitDiagnostics diagnostics,float size,StaticLayout layout,float width,float left,float right,int top,int bottom,TranslationFitDiagnostics.Reason reason){
        if(diagnostics!=null)diagnostics.measured(size,layout.getLineCount(),width,left,right,top==Integer.MAX_VALUE?0:top,bottom==Integer.MIN_VALUE?0:bottom,reason);
    }
}
