package com.plasticbuild.ripple.formula;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Looper;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** Synchronous IO/worker API. Caller encloses it in LocalVisionRuntime's shared auxiliary-work mutex. */
public final class FormulaRecognizer {
    public enum Phase { VERIFYING_MODEL, LOADING, ENCODING, DECODING }
    public interface Progress { void phase(Phase phase); default void tokens(int generated) { } }
    public static final class Result {
        public final String latex, modelRevision=FormulaModelPack.REVISION;
        public final int generatedTokens;
        Result(String latex,int generatedTokens){this.latex=latex;this.generatedTokens=generatedTokens;}
    }
    private static final ReentrantLock LANE=new ReentrantLock();
    private final FormulaModelStore store;
    public FormulaRecognizer(FormulaModelStore store){this.store=Objects.requireNonNull(store);}

    /** Never downloads. Borrowed source is neither mutated nor recycled. No retained sessions after return. */
    public Result recognize(Bitmap source,FormulaCancellation cancellation,BooleanSupplier current,Progress progress)throws IOException {
        if(source==null||source.isRecycled())throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        return recognize(source,new Rect(0,0,source.getWidth(),source.getHeight()),cancellation,current,progress);
    }
    public Result recognize(Bitmap source,Rect selection,FormulaCancellation cancellation,BooleanSupplier current,Progress progress)throws IOException {
        if(Looper.myLooper()==Looper.getMainLooper())throw new IllegalStateException("Formula recognition must run off Main");
        try(FormulaInput input=FormulaInput.prepare(source,selection,cancellation)){return recognize(input,cancellation,current,progress);}
    }
    /** Caller owns input until return. Prepare it while the capture bitmap owner is still valid. */
    public Result recognize(FormulaInput input,FormulaCancellation cancellation,BooleanSupplier current,Progress progress)throws IOException {
        if(Looper.myLooper()==Looper.getMainLooper())throw new IllegalStateException("Formula recognition must run off Main");
        Objects.requireNonNull(current);Objects.requireNonNull(progress);OrtFormulaEngine.check(cancellation,current);
        if(!LANE.tryLock())throw new FormulaFailure(FormulaFailure.Code.BUSY);
        try(FormulaInput.Use use=input.acquire()){
            progress.phase(Phase.VERIFYING_MODEL);
            try(FormulaModelStore.PackLease pack=store.acquireVerified(cancellation)){
                OrtFormulaEngine.check(cancellation,current);
                progress.phase(Phase.LOADING);
                try(OrtFormulaEngine engine=new OrtFormulaEngine(pack,cancellation)){
                    OrtFormulaEngine.check(cancellation,current);
                    return engine.recognize(use.pixels,cancellation,current,progress);
                }
            }
        } catch(OutOfMemoryError memory){throw new FormulaFailure(FormulaFailure.Code.RUNTIME,memory);}
        finally{LANE.unlock();}
    }
}
