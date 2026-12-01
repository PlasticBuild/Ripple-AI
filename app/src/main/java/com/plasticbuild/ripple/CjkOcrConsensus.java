package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/** Same-scan confirmation of a narrowly bounded Han element rejected only by confidence. */
final class CjkOcrConsensus {
    static final int MAX_PER_READER = 64;
    enum OfferReason { NOT_CHECKED, READER, ELEMENT_COUNT, MISSING_TEXT, RAW_LENGTH, CONFIDENCE,
        WORD_GATE, LINE_TEXT, LENGTH, NON_HAN, REPETITION, BOUNDS, GLYPH_GEOMETRY, LINE_GEOMETRY,
        SCORE, SCAN_SIZE, CAPACITY, RETAINED }
    enum Confirmation { NOT_CHECKED, NO_AGREEMENT, TEXT_CONFLICT, DUPLICATE, CONFIRMED }
    /** Debug-only value data: never retains OCR strings, hashes, candidates or exceptions. */
    static final class Trace {
        OfferReason offer=OfferReason.NOT_CHECKED;
        Confirmation confirmation=Confirmation.NOT_CHECKED;
        int elementChars=-1,lineChars=-1,codePoints=-1,hanPoints=-1,otherPoints=-1,lineEqual=-1;
        Rect elementBox,peerBox;
        float lineWordCoverage=-1,lineRowCoverage=-1,lineIou=-1,lineCenterGap=-1;
        int peerRetained,peerOpposite,peerAligned,peerEqual,peerConflicts,peerReader=-1,peerTextEqual=-1;
        float peerWordCoverage=-1,peerRowCoverage=-1,peerIou=-1,peerCenterGap=-1;
        CjkOcrRoi.Status roi=CjkOcrRoi.Status.NOT_ATTEMPTED;
        int roiChoice=-1,roiChars=-1,roiWords=-1;float roiConfidence=-1,roiMinWordConfidence=-1;Rect roiBox;
    }
    static final class Rejected {
        final CopyOcr.Candidate word;
        final String normalized;
        final Trace trace;
        Rejected(CopyOcr.Candidate word, String normalized, Trace trace) {
            this.word = word;
            this.normalized = normalized;
            this.trace = trace;
        }
    }
    private final List<Rejected> rejected = new ArrayList<>();
    private final int[] counts = new int[2];
    private int scanWidth, scanHeight;

    static final class Conflict {
        final Rejected chinese,japanese;
        Conflict(Rejected chinese,Rejected japanese){this.chinese=chinese;this.japanese=japanese;}
    }

    /** Genuine two-reader text conflicts, independent of whether debug recording exists. */
    List<Conflict> conflicts(){
        List<Conflict> result=new ArrayList<>();
        for(Rejected chinese:rejected){
            if(chinese.word.script!=1)continue;
            Rejected peer=null;boolean ambiguous=false;
            for(Rejected other:rejected){
                if(other==chinese||!agrees(chinese.word.box,other.word.box))continue;
                if(other.word.script==3&&!chinese.normalized.equals(other.normalized)){
                    if(peer!=null&&!peer.normalized.equals(other.normalized)){ambiguous=true;break;}
                    peer=other;
                }
            }
            if(peer==null||ambiguous)continue;
            for(Rejected other:rejected)if(agrees(chinese.word.box,other.word.box)&&
                !other.normalized.equals(chinese.normalized)&&!other.normalized.equals(peer.normalized)){ambiguous=true;break;}
            if(ambiguous)continue;
            boolean duplicate=false;
            for(Conflict existing:result)if(agrees(existing.chinese.word.box,chinese.word.box)){duplicate=true;break;}
            if(!duplicate)result.add(new Conflict(chinese,peer));
        }
        return result;
    }

    static boolean aligned(Rect a,Rect b){return agrees(a,b);}

    Rejected offer(String text, Rect box, float rawConfidence, float lineConfidence, int reader,
                   int elements, String lineText, Rect lineBox, int width, int height) {
        return offer(text,box,rawConfidence,lineConfidence,reader,elements,lineText,lineBox,width,height,null);
    }

    Rejected offer(String text, Rect box, float rawConfidence, float lineConfidence, int reader,
                   int elements, String lineText, Rect lineBox, int width, int height, Trace trace) {
        if(trace!=null){trace.elementChars=text==null?-1:text.length();trace.lineChars=lineText==null?-1:lineText.length();trace.elementBox=box==null?null:new Rect(box);}
        if (reader != 1 && reader != 3) return reject(trace,OfferReason.READER);
        if (elements != 1) return reject(trace,OfferReason.ELEMENT_COUNT);
        if (text == null || lineText == null) return reject(trace,OfferReason.MISSING_TEXT);
        if (text.length() > 64 || lineText.length() > 64) return reject(trace,OfferReason.RAW_LENGTH);
        if (!OcrAcceptance.available(rawConfidence) || rawConfidence < .55f || rawConfidence >= .60f ||
            !OcrAcceptance.available(lineConfidence) || lineConfidence < .55f) return reject(trace,OfferReason.CONFIDENCE);
        if (OcrAcceptance.word(text, rawConfidence, lineConfidence, reader, elements) ||
            !OcrAcceptance.word(text, .60f, lineConfidence, reader, elements)) return reject(trace,OfferReason.WORD_GATE);
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFC);
        boolean lineEqual=normalized.equals(Normalizer.normalize(lineText, Normalizer.Form.NFC));
        int length = normalized.codePointCount(0, normalized.length());
        if(trace!=null){
            trace.lineEqual=lineEqual?1:0;trace.codePoints=length;trace.hanPoints=0;
            for(int at=0;at<normalized.length();){int cp=normalized.codePointAt(at);at+=Character.charCount(cp);if(Character.UnicodeScript.of(cp)==Character.UnicodeScript.HAN)trace.hanPoints++;}
            trace.otherPoints=length-trace.hanPoints;
            float[] geometry=geometry(box,lineBox);trace.lineWordCoverage=geometry[0];trace.lineRowCoverage=geometry[1];trace.lineIou=geometry[2];trace.lineCenterGap=geometry[3];
        }
        if (!lineEqual) return reject(trace,OfferReason.LINE_TEXT);
        if (length < 4 || length > 32) return reject(trace,OfferReason.LENGTH);
        int first = -1;
        boolean diverse = false;
        for (int at = 0; at < normalized.length();) {
            int cp = normalized.codePointAt(at);
            at += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) != Character.UnicodeScript.HAN) return reject(trace,OfferReason.NON_HAN);
            if (first == -1) first = cp;
            else if (cp != first) diverse = true;
        }
        if (!diverse) return reject(trace,OfferReason.REPETITION);
        if (!inside(box, width, height) || !inside(lineBox, width, height)) return reject(trace,OfferReason.BOUNDS);
        // A horizontal Han caption needs plausible individual glyph space, not a tiny icon box.
        if (box.height() < 6 || box.width() < box.height() ||
            box.width() < length * box.height() * .30f || box.width() > length * box.height() * 2f)
            return reject(trace,OfferReason.GLYPH_GEOMETRY);
        if (!agrees(box, lineBox)) return reject(trace,OfferReason.LINE_GEOMETRY);
        float score = CopyOcr.score(text, rawConfidence, reader);
        if (!Float.isFinite(score) || score < 0) return reject(trace,OfferReason.SCORE);
        if (scanWidth != 0 && (width != scanWidth || height != scanHeight)) return reject(trace,OfferReason.SCAN_SIZE);
        int index = reader == 1 ? 0 : 1;
        if (counts[index] >= MAX_PER_READER) return reject(trace,OfferReason.CAPACITY);
        scanWidth = width;
        scanHeight = height;
        counts[index]++;
        Rejected entry = new Rejected(new CopyOcr.Candidate(text, box, score, reader, rawConfidence), normalized, trace);
        rejected.add(entry);
        if(trace!=null)trace.offer=OfferReason.RETAINED;
        return entry;
    }

    /** Preserve the Chinese reader's original text, geometry, score and provenance. */
    List<Rejected> confirmed() {
        List<Rejected> result = new ArrayList<>();
        for (Rejected chinese : rejected) {
            if (chinese.word.script != 1) continue;
            if(chinese.trace!=null)describePeers(chinese);
            boolean agreement = false, conflict = false, duplicate = false;
            for (Rejected other : rejected) {
                if (other == chinese || !agrees(chinese.word.box, other.word.box)) continue;
                if (!chinese.normalized.equals(other.normalized)) { conflict = true; break; }
                if (other.word.script == 3) agreement = true;
            }
            if (!agreement || conflict) {
                if(chinese.trace!=null)chinese.trace.confirmation=conflict?Confirmation.TEXT_CONFLICT:Confirmation.NO_AGREEMENT;
                continue;
            }
            for (Rejected previous : result) {
                if (chinese.normalized.equals(previous.normalized) && agrees(chinese.word.box, previous.word.box)) {
                    duplicate = true;
                    break;
                }
            }
            if(chinese.trace!=null)chinese.trace.confirmation=duplicate?Confirmation.DUPLICATE:Confirmation.CONFIRMED;
            if (!duplicate) result.add(chinese);
        }
        return result;
    }

    private static Rejected reject(Trace trace,OfferReason reason){if(trace!=null)trace.offer=reason;return null;}

    /** Observes all retained peers without changing the original first-conflict decision loop. */
    private void describePeers(Rejected chinese){
        Trace trace=chinese.trace;
        trace.peerRetained=trace.peerOpposite=trace.peerAligned=trace.peerEqual=trace.peerConflicts=0;
        trace.peerReader=trace.peerTextEqual=-1;trace.peerBox=null;
        trace.peerWordCoverage=trace.peerRowCoverage=trace.peerIou=trace.peerCenterGap=-1;
        for(Rejected other:rejected){
            if(other==chinese)continue;
            trace.peerRetained++;
            boolean equal=chinese.normalized.equals(other.normalized);
            if(agrees(chinese.word.box,other.word.box)){trace.peerAligned++;if(equal)trace.peerEqual++;else trace.peerConflicts++;}
            if(other.word.script!=3)continue;
            trace.peerOpposite++;
            float[] metrics=geometry(chinese.word.box,other.word.box);
            if(metrics[2]>trace.peerIou){
                trace.peerReader=other.word.script;trace.peerTextEqual=equal?1:0;trace.peerBox=new Rect(other.word.box);
                trace.peerWordCoverage=metrics[0];trace.peerRowCoverage=metrics[1];trace.peerIou=metrics[2];trace.peerCenterGap=metrics[3];
            }
        }
    }

    private static float[] geometry(Rect a,Rect b){
        if(a==null||b==null||a.isEmpty()||b.isEmpty())return new float[]{-1,-1,-1,-1};
        int width=Math.min(a.right,b.right)-Math.max(a.left,b.left),height=Math.min(a.bottom,b.bottom)-Math.max(a.top,b.top);
        float intersection=Math.max(0,width)*(float)Math.max(0,height),areaA=a.width()*(float)a.height(),areaB=b.width()*(float)b.height();
        return new float[]{intersection/areaA,intersection/areaB,intersection/(areaA+areaB-intersection),
            Math.abs((a.top+a.bottom)-(b.top+b.bottom))/(2f*Math.min(a.height(),b.height()))};
    }

    private static boolean inside(Rect box, int width, int height) {
        return box != null && width > 0 && height > 0 && box.left >= 0 && box.top >= 0 &&
            box.right <= width && box.bottom <= height && box.width() >= 4 && box.height() >= 4;
    }

    private static boolean agrees(Rect a, Rect b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        int width = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        int height = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
        if (width <= 0 || height <= 0) return false;
        float intersection = width * (float) height;
        float areaA = a.width() * (float) a.height(), areaB = b.width() * (float) b.height();
        return intersection / areaA >= .90f && intersection / areaB >= .90f &&
            intersection / (areaA + areaB - intersection) >= .85f &&
            Math.abs((a.top + a.bottom) - (b.top + b.bottom)) <= Math.min(a.height(), b.height()) * .30f;
    }
}
