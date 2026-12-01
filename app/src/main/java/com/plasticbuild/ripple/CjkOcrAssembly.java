package com.plasticbuild.ripple;

import android.graphics.Rect;
import com.google.mlkit.vision.text.Text;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Only ordered, axis-aligned symbol geometry may split an accepted Chinese/Japanese element. */
final class CjkOcrAssembly {
    static final class Symbol {
        final String text;final Rect box;final float confidence;
        Symbol(String text,Rect box,float confidence){this.text=text;this.box=box;this.confidence=confidence;}
    }
    static List<CopyOcr.Candidate> split(CopyOcr.Candidate candidate,Text.Element element){
        if(!eligible(candidate))return Collections.singletonList(candidate);
        try{
            List<Text.Symbol> source=element.getSymbols();if(source==null||source.isEmpty()||source.size()>256)return Collections.singletonList(candidate);
            List<Symbol> symbols=new ArrayList<>(source.size());
            for(Text.Symbol symbol:source){if(symbol==null)return Collections.singletonList(candidate);symbols.add(new Symbol(symbol.getText(),symbol.getBoundingBox(),symbol.getConfidence()));}
            return split(candidate,symbols);
        }catch(Throwable ignored){return Collections.singletonList(candidate);}
    }
    static boolean eligible(CopyOcr.Candidate candidate){return (candidate.script==1||candidate.script==3)&&!candidate.box.isEmpty()&&Float.isFinite(candidate.score)&&candidate.score>=0&&candidate.text.codePointCount(0,candidate.text.length())<=256&&scriptText(candidate.text,candidate.script);}
    static boolean scriptText(String text,int reader){
        if(text.isEmpty())return false;
        for(int at=0;at<text.length();){int cp=text.codePointAt(at);at+=Character.charCount(cp);int type=Character.getType(cp);
            if(type==Character.NON_SPACING_MARK||type==Character.COMBINING_SPACING_MARK||type==Character.ENCLOSING_MARK||Character.isWhitespace(cp)||Character.isDigit(cp))return false;
            if(Character.isLetter(cp)){Character.UnicodeScript script=Character.UnicodeScript.of(cp);if(script==Character.UnicodeScript.HAN||reader==3&&(script==Character.UnicodeScript.HIRAGANA||script==Character.UnicodeScript.KATAKANA))continue;return false;}
            if(",.!?;:".indexOf(cp)>=0||cp>=0x3000&&cp<=0x303f||cp>=0xff00&&cp<=0xff65)continue;
            return false;
        }
        return true;
    }
    static List<CopyOcr.Candidate> split(CopyOcr.Candidate candidate,List<Symbol> symbols){
        if(!eligible(candidate)||symbols.size()>256||symbols.size()!=candidate.text.codePointCount(0,candidate.text.length()))return Collections.singletonList(candidate);
        List<CopyOcr.Candidate> output=new ArrayList<>(symbols.size());StringBuilder joined=new StringBuilder();int right=candidate.box.left;
        for(Symbol symbol:symbols){
            if(symbol==null||symbol.text==null||symbol.text.codePointCount(0,symbol.text.length())!=1||!scriptText(symbol.text,candidate.script)||symbol.box==null||symbol.box.isEmpty())return Collections.singletonList(candidate);
            Rect box=symbol.box;
            if(box.top!=candidate.box.top||box.bottom!=candidate.box.bottom||box.left<right||box.left<candidate.box.left||box.right>candidate.box.right||output.isEmpty()&&box.left!=candidate.box.left)return Collections.singletonList(candidate);
            float confidence=OcrAcceptance.confidence(symbol.confidence,candidate.confidence);if(!OcrAcceptance.available(confidence))return Collections.singletonList(candidate);
            float score=CopyOcr.score(symbol.text,confidence,candidate.script);if(!Float.isFinite(score)||score<0)return Collections.singletonList(candidate);
            output.add(new CopyOcr.Candidate(symbol.text,box,score,candidate.script,confidence,candidate.sourceLineKey));joined.append(symbol.text);right=box.right;
        }
        return !output.isEmpty()&&right==candidate.box.right&&joined.toString().equals(candidate.text)?output:Collections.singletonList(candidate);
    }
}
