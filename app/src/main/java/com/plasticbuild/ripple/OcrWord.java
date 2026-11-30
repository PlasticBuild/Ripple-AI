package com.plasticbuild.ripple;
import android.graphics.RectF;
/** Recognized text with screenshot-space geometry. */
public interface OcrWord {
 String text(); RectF bounds();
 /** Reader score when provided. Not a calibrated probability of correctness. */
 default float confidence(){return Float.NaN;}
 /** Opaque, scan-scoped recognition-line identity. No reader, text or image is retained. */
 default Object sourceLineKey(){return null;}
}
