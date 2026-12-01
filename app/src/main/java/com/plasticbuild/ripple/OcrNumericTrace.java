package com.plasticbuild.ripple;

import android.graphics.Rect;
import java.util.ArrayList;
import java.util.List;

/** Bounded inspection metadata only. Never retains text, pixels, reader/Task or caller ownership. */
final class OcrNumericTrace {
 static final int READERS=5, PER_READER=16;
 enum Stage { OBSERVED, BOUNDS_REJECTED, ADMISSION_REJECTED, SCORE_REJECTED, CANDIDATE, ACCEPTED, MERGED_OUT }
 static final class Row {
  final int reader,left,top,right,bottom,lineElements;
  final boolean boxPresent;
  final float raw,line,used;
  Stage stage=Stage.OBSERVED;
  private Row(int reader,Rect box,float raw,float line,float used,int elements){
   this.reader=reader;boxPresent=box!=null;
   left=box==null?0:box.left;top=box==null?0:box.top;
   right=box==null?0:box.right;bottom=box==null?0:box.bottom;
   this.raw=raw;this.line=line;this.used=used;lineElements=elements;
  }
 }
 private final int[] seen=new int[READERS],retained=new int[READERS];
 private final List<Row> rows=new ArrayList<>();
 static boolean singleDecimal(String text){
  return text!=null && !text.isEmpty() && text.codePointCount(0,text.length())==1 && Character.isDigit(text.codePointAt(0));
 }
 Row observe(int reader,Rect box,float raw,float line,float used,int lineElements){
  if(reader<0 || reader>=READERS)return null;
  if(seen[reader]<Integer.MAX_VALUE)seen[reader]++;
  if(retained[reader]>=PER_READER)return null;
  retained[reader]++;
  Row row=new Row(reader,box,raw,line,used,lineElements);rows.add(row);return row;
 }
 static void decide(Row row,Stage stage){if(row!=null)row.stage=stage;}
 private static String confidence(float value){
  return OcrAcceptance.available(value)?Float.toString(value):"unavailable";
 }
 List<String> lines(){
  List<String> result=new ArrayList<>(READERS+rows.size());
  for(int reader=0;reader<READERS;reader++)result.add("Numeric trace reader="+reader+
      " observed="+seen[reader]+" detailed="+retained[reader]+" omitted="+(seen[reader]-retained[reader]));
  for(Row row:rows)result.add("Numeric trace reader="+row.reader+" stage="+row.stage.name()+
      " box="+(row.boxPresent?row.left+","+row.top+","+row.right+","+row.bottom:"unavailable")+
      " raw="+confidence(row.raw)+" line="+confidence(row.line)+" used="+confidence(row.used)+
      " elements="+row.lineElements);
  return result;
 }
}
