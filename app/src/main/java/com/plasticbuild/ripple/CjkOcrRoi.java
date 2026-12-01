package com.plasticbuild.ripple;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Optional local reread of genuine Chinese/Japanese conflicts; never an AI request or replay. */
final class CjkOcrRoi {
    static final int SCALE=2,MAX_ROIS=2,MAX_WIDTH=1024,MAX_HEIGHT=192,MAX_PIXELS=131072,MAX_TOTAL_PIXELS=262144;
    static final long TOTAL_MS=8000,AWAIT_MS=4000;
    enum Status { NOT_ATTEMPTED, BUSY, COUNT_LIMIT, SIZE_LIMIT, DEADLINE, TIMEOUT, CANCELLED, FAILED,
        MULTIPLE_LINES, TEXT, CONFIDENCE, BOX, ALTERNATIVE, ACCEPTED }
    interface Check { void current() throws InterruptedException; }
    interface Clock { long now(); }
    interface Factory { Engine open(); }
    interface Engine { Pending start(Bitmap bitmap); void close(); }
    interface Pending {
        Observation await(long milliseconds) throws InterruptedException,ExecutionException,TimeoutException;
        void onComplete(Runnable callback);
        boolean complete();
    }
    static final class Slot {
        private final AtomicBoolean held=new AtomicBoolean();
        private volatile Lease owner;
        boolean acquire(){return held.compareAndSet(false,true);}
        boolean busy(){return held.get();}
        void retain(Lease lease){owner=lease;}
        void release(){owner=null;held.set(false);}
    }
    static final class Word {
        final String text;final Rect box;final float confidence;final List<CjkOcrAssembly.Symbol> symbols;
        Word(String text,Rect box,float confidence){this(text,box,confidence,Collections.emptyList());}
        Word(String text,Rect box,float confidence,List<CjkOcrAssembly.Symbol> symbols){this.text=text;this.box=box==null?null:new Rect(box);this.confidence=confidence;this.symbols=symbols;}
    }
    static final class Row {
        final String text;final Rect box;final float confidence;final List<Word> words;
        Row(String text,Rect box,float confidence,List<Word> words){this.text=text;this.box=box==null?null:new Rect(box);this.confidence=confidence;this.words=words;}
    }
    static final class Observation {
        final List<Row> rows;final boolean overflow;
        Observation(List<Row> rows){this(rows,false);}
        Observation(List<Row> rows,boolean overflow){this.rows=rows;this.overflow=overflow;}
    }
    static final class Recovered {
        final CjkOcrConsensus.Conflict conflict;final String text;final Rect box;final float confidence;
        final List<CopyOcr.Candidate> words,copyWords;
        Recovered(CjkOcrConsensus.Conflict conflict,String text,Rect box,float confidence,List<CopyOcr.Candidate> words,List<CopyOcr.Candidate> copyWords){
            this.conflict=conflict;this.text=text;this.box=new Rect(box);this.confidence=confidence;this.words=words;this.copyWords=copyWords;
        }
    }
    static final class Result {
        final List<Recovered> recovered=new ArrayList<>();boolean complete=true;long deadline;
    }
    private static final Slot SHARED=new Slot();
    private final Factory factory;private final Clock clock;private final Slot slot;
    CjkOcrRoi(Factory factory,Clock clock,Slot slot){this.factory=factory;this.clock=clock;this.slot=slot;}
    static Result recover(Bitmap source,CjkOcrConsensus consensus,Check check)throws InterruptedException{
        List<CjkOcrConsensus.Conflict> conflicts=null;
        try{
            conflicts=consensus.conflicts();
            return new CjkOcrRoi(MlEngine::new,SystemClock::elapsedRealtime,SHARED).run(source,conflicts,check);
        }catch(RuntimeException|LinkageError|OutOfMemoryError failure){
            if(conflicts!=null)for(CjkOcrConsensus.Conflict conflict:conflicts)mark(conflict,Status.FAILED);
            Result result=new Result();result.complete=false;return result;
        }
    }

    Result run(Bitmap source,List<CjkOcrConsensus.Conflict> conflicts,Check check)throws InterruptedException{
        long deadline=clock.now()+TOTAL_MS;Result result=new Result();result.deadline=deadline;int requests=0,pixels=0;List<Rect> seen=new ArrayList<>();
        List<CjkOcrConsensus.Conflict> ordered=new ArrayList<>(conflicts);
        ordered.sort(Comparator.comparingInt((CjkOcrConsensus.Conflict c)->c.chinese.word.box.top).thenComparingInt(c->c.chinese.word.box.left));
        for(CjkOcrConsensus.Conflict conflict:ordered){
            check.current();
            if(conflict.chinese.word.script!=1||conflict.japanese.word.script!=3||
                conflict.chinese.normalized.equals(conflict.japanese.normalized)||
                !CjkOcrConsensus.aligned(conflict.chinese.word.box,conflict.japanese.word.box)){
                mark(conflict,Status.ALTERNATIVE);result.complete=false;continue;
            }
            boolean duplicate=false;for(Rect previous:seen)if(CjkOcrConsensus.aligned(previous,conflict.chinese.word.box)){duplicate=true;break;}
            if(duplicate)continue;seen.add(new Rect(conflict.chinese.word.box));
            if(requests>=MAX_ROIS){mark(conflict,Status.COUNT_LIMIT);result.complete=false;continue;}
            if(clock.now()>=deadline){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
            Rect region=cropBounds(conflict,source.getWidth(),source.getHeight());
            if(region==null){mark(conflict,Status.SIZE_LIMIT);result.complete=false;continue;}
            int width=region.width()*SCALE,height=region.height()*SCALE,count=width*height;
            if(pixels+count>MAX_TOTAL_PIXELS){mark(conflict,Status.SIZE_LIMIT);result.complete=false;continue;}
            if(!slot.acquire()){mark(conflict,Status.BUSY);result.complete=false;continue;}
            requests++;pixels+=count;Lease lease=null;Pending pending=null;Recovered accepted=null;
            try{
                check.current();if(clock.now()>=deadline){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
                Bitmap crop=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
                lease=new Lease(crop,slot);
                new Canvas(crop).drawBitmap(source,region,new Rect(0,0,width,height),new Paint(Paint.FILTER_BITMAP_FLAG));
                check.current();if(clock.now()>=deadline){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
                lease.engine=factory.open();
                check.current();if(clock.now()>=deadline){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
                lease.dispatched=true;pending=lease.engine.start(crop);Lease owned=lease;
                pending.onComplete(owned::taskFinished); // Captures only this lease, never a screen/source owner.
                long remaining=deadline-clock.now();
                if(remaining<=0){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
                Observation observed=pending.await(Math.min(AWAIT_MS,remaining));
                check.current();if(clock.now()>=deadline){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
                accepted=validate(conflict,observed,region,width,height);
                if(accepted==null)result.complete=false;
            }catch(InterruptedException cancelled){mark(conflict,Status.CANCELLED);throw cancelled;}
             catch(TimeoutException timeout){mark(conflict,Status.TIMEOUT);result.complete=false;}
             catch(ExecutionException|RuntimeException|LinkageError failure){mark(conflict,Status.FAILED);result.complete=false;}
             catch(OutOfMemoryError failure){mark(conflict,Status.FAILED);result.complete=false;}
            finally{
                if(lease==null)slot.release();
                else{
                    try{if(pending==null?!lease.dispatched:pending.complete())lease.taskFinished();}
                    catch(RuntimeException|LinkageError|OutOfMemoryError failure){mark(conflict,Status.FAILED);result.complete=false;accepted=null;}
                    finally{lease.parseFinished();}
                }
            }
            check.current();
            if(clock.now()>=deadline){mark(conflict,Status.DEADLINE);result.complete=false;continue;}
            if(accepted!=null){
                if(lease==null||!lease.retired||!lease.clean){mark(conflict,Status.FAILED);result.complete=false;}
                else{mark(conflict,Status.ACCEPTED);result.recovered.add(accepted);}
            }
        }
        check.current();
        if(clock.now()>=deadline){
            for(Recovered row:result.recovered)mark(row.conflict,Status.DEADLINE);
            result.recovered.clear();result.complete=false;
        }
        return result;
    }

    /** Task completion and caller parsing are independent holds on these owned resources. */
    static final class Lease {
        final Bitmap crop;final Slot slot;Engine engine;
        private boolean taskDone,parseDone;boolean dispatched;volatile boolean retired,clean;
        Lease(Bitmap crop,Slot slot){this.crop=crop;this.slot=slot;slot.retain(this);}
        synchronized void taskFinished(){taskDone=true;retire();}
        synchronized void parseFinished(){parseDone=true;retire();}
        private void retire(){
            if(retired||!taskDone||!parseDone)return;
            boolean closed=true,recycled=true;
            try{if(engine!=null)engine.close();}catch(RuntimeException|LinkageError|OutOfMemoryError failure){closed=false;}
            try{crop.recycle();}catch(RuntimeException|LinkageError|OutOfMemoryError failure){recycled=false;}
            clean=closed&&recycled;retired=true;
            if(clean)slot.release(); // Uncertain cleanup poisons the single optional slot instead of accumulating work.
        }
    }

    static Rect cropBounds(CjkOcrConsensus.Conflict conflict,int width,int height){
        Rect page=new Rect(0,0,width,height);
        if(!page.contains(conflict.chinese.word.box)||!page.contains(conflict.japanese.word.box))return null;
        Rect region=new Rect(conflict.chinese.word.box);region.union(conflict.japanese.word.box);
        int padding=Math.max(8,Math.min(16,region.height()/3));region.inset(-padding,-padding);
        if(!region.intersect(0,0,width,height)||region.width()<=0||region.height()<=0||
            region.width()>MAX_WIDTH/SCALE||region.height()>MAX_HEIGHT/SCALE||
            region.width()*(long)region.height()*SCALE*SCALE>MAX_PIXELS)return null;
        return region;
    }
    static Rect map(Rect local,Rect region,int width,int height){
        if(local==null||local.isEmpty()||local.left<0||local.top<0||local.right>width||local.bottom>height)return null;
        Rect mapped=new Rect(region.left+local.left/SCALE,region.top+local.top/SCALE,
            region.left+(local.right+SCALE-1)/SCALE,region.top+(local.bottom+SCALE-1)/SCALE);
        return !mapped.isEmpty()&&region.contains(mapped)?mapped:null;
    }
    private static boolean han(String text,int minimum,int maximum){
        if(text==null||text.length()>64)return false;int points=text.codePointCount(0,text.length());
        if(points<minimum||points>maximum)return false;
        for(int at=0;at<text.length();){int cp=text.codePointAt(at);at+=Character.charCount(cp);if(Character.UnicodeScript.of(cp)!=Character.UnicodeScript.HAN)return false;}
        return true;
    }
    private static Recovered validate(CjkOcrConsensus.Conflict conflict,Observation observed,Rect region,int width,int height){
        if(observed==null||observed.overflow||observed.rows==null||observed.rows.size()!=1){mark(conflict,Status.MULTIPLE_LINES);return null;}
        Row row=observed.rows.get(0);
        if(conflict.chinese.trace!=null&&row!=null){
            CjkOcrConsensus.Trace trace=conflict.chinese.trace;
            trace.roiChars=row.text==null?-1:row.text.length();trace.roiWords=row.words==null?-1:row.words.size();
            trace.roiConfidence=OcrAcceptance.available(row.confidence)?row.confidence:-1;float minimum=2;
            if(row.words!=null)for(int i=0;i<Math.min(32,row.words.size());i++){Word word=row.words.get(i);if(word!=null&&OcrAcceptance.available(word.confidence))minimum=Math.min(minimum,word.confidence);}
            trace.roiMinWordConfidence=minimum>1?-1:minimum;
        }
        if(row==null||!han(row.text,4,32)||row.words==null||row.words.isEmpty()||row.words.size()>32){mark(conflict,Status.TEXT);return null;}
        if(!OcrAcceptance.available(row.confidence)||row.confidence<.60f){mark(conflict,Status.CONFIDENCE);return null;}
        Rect bounds=map(row.box,region,width,height);
        if(conflict.chinese.trace!=null)conflict.chinese.trace.roiBox=bounds==null?null:new Rect(bounds);
        if(bounds==null||bounds.width()<bounds.height()||!CjkOcrConsensus.aligned(bounds,conflict.chinese.word.box)||!CjkOcrConsensus.aligned(bounds,conflict.japanese.word.box)){mark(conflict,Status.BOX);return null;}
        StringBuilder joined=new StringBuilder();List<CopyOcr.Candidate> words=new ArrayList<>(),copyWords=new ArrayList<>();
        int nativeRight=-1,weight=0;float total=0;
        for(Word word:row.words){
            if(word==null||!han(word.text,1,32)||joined.length()+word.text.length()>64){mark(conflict,Status.TEXT);return null;}
            if(!OcrAcceptance.available(word.confidence)||word.confidence<.60f||!OcrAcceptance.word(word.text,word.confidence,row.confidence,1,row.words.size())){mark(conflict,Status.CONFIDENCE);return null;}
            Rect box=map(word.box,region,width,height);
            // Exact native ordering is authoritative. Conservative floor/ceil mapping
            // may create a one-source-pixel overlap at an adjacent odd native edge.
            // Retain both callers' normal geometry gates (ScreenOcr is stricter
            // than CopyOcr's two-by-three minimum), never just a nonempty map.
            if(box==null||box.width()<=3||box.height()<=3||
                !bounds.contains(box)||word.box.left<nativeRight){mark(conflict,Status.BOX);return null;}nativeRight=word.box.right;
            CopyOcr.Candidate candidate=new CopyOcr.Candidate(word.text,box,CopyOcr.score(word.text,word.confidence,1),1,word.confidence);
            if(!Float.isFinite(candidate.score)||candidate.score<0){mark(conflict,Status.CONFIDENCE);return null;}
            words.add(candidate);joined.append(word.text);int length=word.text.codePointCount(0,word.text.length());total+=word.confidence*length;weight+=length;
            List<CjkOcrAssembly.Symbol> symbols=new ArrayList<>();
            if(word.symbols!=null&&word.symbols.size()<=256)for(CjkOcrAssembly.Symbol symbol:word.symbols){
                if(symbol==null)break;Rect mapped=map(symbol.box,region,width,height);if(mapped==null)break;
                symbols.add(new CjkOcrAssembly.Symbol(symbol.text,mapped,symbol.confidence));
            }
            copyWords.addAll(CjkOcrAssembly.split(candidate,symbols));
        }
        String normalized=Normalizer.normalize(row.text,Normalizer.Form.NFC);
        boolean chinese=normalized.equals(conflict.chinese.normalized),japanese=normalized.equals(conflict.japanese.normalized);
        if(!normalized.equals(Normalizer.normalize(joined,Normalizer.Form.NFC))||chinese==japanese){mark(conflict,Status.ALTERNATIVE);return null;}
        if(conflict.chinese.trace!=null){conflict.chinese.trace.roiChoice=chinese?1:3;conflict.chinese.trace.roiConfidence=row.confidence;conflict.chinese.trace.roiBox=new Rect(bounds);}
        return new Recovered(conflict,row.text,bounds,total/weight,words,copyWords);
    }
    private static void mark(CjkOcrConsensus.Conflict conflict,Status status){if(conflict.chinese.trace!=null)conflict.chinese.trace.roi=status;}

    private static final class MlEngine implements Engine {
        private final TextRecognizer reader=TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
        public Pending start(Bitmap bitmap){
            // Allocate the wrapper/input before dispatch, so no wrapper allocation can
            // fail after launching native work but before returning its lifetime handle.
            MlPending pending=new MlPending();InputImage input=InputImage.fromBitmap(bitmap,0);
            pending.task=reader.process(input);return pending;
        }
        public void close(){reader.close();}
    }
    private static final class MlPending implements Pending {
        Task<Text> task;
        public Observation await(long ms)throws InterruptedException,ExecutionException,TimeoutException{return observation(Tasks.await(task,ms,TimeUnit.MILLISECONDS));}
        public void onComplete(Runnable callback){task.addOnCompleteListener(Runnable::run,ignored->callback.run());}
        public boolean complete(){return task.isComplete();}
    }
    private static Observation observation(Text text){
        List<Row> rows=new ArrayList<>();boolean overflow=false;
        outer:for(Text.TextBlock block:text.getTextBlocks())for(Text.Line line:block.getLines()){
            if(rows.size()>=2){overflow=true;break outer;}
            if(line.getText()==null||line.getText().length()>64||line.getElements().size()>32){overflow=true;break outer;}
            List<Word> words=new ArrayList<>();int characters=0;
            for(Text.Element element:line.getElements()){
                if(element.getText()==null||element.getText().length()>64||characters+element.getText().length()>64){overflow=true;break outer;}
                characters+=element.getText().length();
                List<CjkOcrAssembly.Symbol> symbols=new ArrayList<>();
                if(element.getSymbols()!=null&&element.getSymbols().size()==element.getText().codePointCount(0,element.getText().length())&&element.getSymbols().size()<=64)
                    for(Text.Symbol symbol:element.getSymbols()){
                        if(symbol==null||symbol.getText()==null||symbol.getText().length()>2){symbols.clear();break;}
                        symbols.add(new CjkOcrAssembly.Symbol(symbol.getText(),symbol.getBoundingBox(),symbol.getConfidence()));
                    }
                words.add(new Word(element.getText(),element.getBoundingBox(),element.getConfidence(),symbols));
            }
            rows.add(new Row(line.getText(),line.getBoundingBox(),line.getConfidence(),words));
        }
        return new Observation(rows,overflow);
    }
}
