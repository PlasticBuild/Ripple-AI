package com.plasticbuild.ripple;
import android.graphics.RectF;
/** Owned OCR word. The rectangle is not modified after construction. */
public final class RecognizedWord implements OcrWord {
 private final String text; private final RectF bounds; private final float confidence;
 private final transient Object sourceLineKey;
 public RecognizedWord(String text,RectF bounds){this(text,bounds,Float.NaN);}
 public RecognizedWord(String text,RectF bounds,float confidence){this(text,bounds,confidence,null);}
 public RecognizedWord(String text,RectF bounds,float confidence,Object sourceLineKey){this.text=text;this.bounds=new RectF(bounds);this.confidence=confidence;this.sourceLineKey=sourceLineKey;}
 public String text(){return text;} public RectF bounds(){return bounds;}
 public float confidence(){return confidence;}
 public Object sourceLineKey(){return sourceLineKey;}
}
