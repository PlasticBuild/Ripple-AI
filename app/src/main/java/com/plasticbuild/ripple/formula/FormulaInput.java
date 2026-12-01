package com.plasticbuild.ripple.formula;

import android.graphics.Bitmap;
import android.graphics.Rect;
import java.nio.FloatBuffer;

/** Owned tensor after sampling. Native inference never borrows the source Bitmap. */
public final class FormulaInput implements AutoCloseable {
    private FloatBuffer pixels;
    private Use active;
    private boolean closeRequested;
    private FormulaInput(FloatBuffer pixels){this.pixels=pixels;}
    /** Caller keeps its immutable bitmap owner alive through this synchronous method only. */
    public static FormulaInput prepare(Bitmap source,Rect selection,FormulaCancellation cancellation)throws FormulaFailure {
        cancellation.check();
        if(source==null||source.isRecycled()||selection==null||selection.left<0||selection.top<0||selection.right>source.getWidth()||selection.bottom>source.getHeight()||selection.isEmpty())
            throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        Rect crop=new Rect(selection);int width=crop.width(),height=crop.height();
        try{
            return new FormulaInput(FormulaBicubic.normalize((row,argb)->{
                cancellation.check();if(source.isRecycled())throw new FormulaFailure(FormulaFailure.Code.STALE_OWNER);
                source.getPixels(argb,0,width,crop.left,crop.top+row,width,1);
            },width,height,cancellation));
        }catch(IllegalStateException failure){throw new FormulaFailure(FormulaFailure.Code.STALE_OWNER,failure);}
    }
    final class Use implements AutoCloseable {
        final FloatBuffer pixels;
        private Use(FloatBuffer pixels){this.pixels=pixels;}
        public void close(){synchronized(FormulaInput.this){if(active==this){active=null;wipe();}}}
    }
    synchronized Use acquire()throws FormulaFailure {
        if(pixels==null||closeRequested)throw new FormulaFailure(FormulaFailure.Code.STALE_OWNER);
        if(active!=null)throw new FormulaFailure(FormulaFailure.Code.BUSY);
        active=new Use(pixels);return active;
    }
    private void wipe(){if(pixels!=null){FormulaTensor.wipe(pixels);pixels=null;}}
    /** An active native reader owns final wiping; a close request cannot clear its live tensor. */
    @Override public synchronized void close(){closeRequested=true;if(active==null)wipe();}
}
