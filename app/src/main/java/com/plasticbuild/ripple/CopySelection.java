package com.plasticbuild.ripple;

import android.graphics.RectF;
import java.util.*;

/** Selection follows a local text column instead of the OCR engine's full-screen index order. */
public final class CopySelection {
 private static Layout cached;
 private CopySelection(){}

 private static RectF bounds(Object value){
  if(value==null)return null;
  try{
   RectF box;
   if(value instanceof RectF)box=(RectF)value;
   else if(value instanceof OcrWord)box=((OcrWord)value).bounds();
   else return null;
   if(box==null || !finite(box.left)||!finite(box.top)||!finite(box.right)||!finite(box.bottom)||box.right<=box.left||box.bottom<=box.top)return null;
   return box;
  }catch(ClassCastException|IllegalArgumentException e){return null;}
 }
 private static boolean finite(float value){return !Float.isNaN(value)&&!Float.isInfinite(value);}

 private static final class Word {
  final int index;
  final float left,top,right,bottom;
  Word(int index,RectF b){this.index=index;left=b.left;top=b.top;right=b.right;bottom=b.bottom;}
  float height(){return bottom-top;}
  float x(){return (left+right)*.5f;}
  float y(){return (top+bottom)*.5f;}
 }
 private static final class Row {
  final List<Word> words=new ArrayList<>();
  float top,bottom,center,height;
  void add(Word w){words.add(w);float n=words.size();center+=(w.y()-center)/n;height+=(w.height()-height)/n;if(n==1){top=w.top;bottom=w.bottom;}else{top=Math.min(top,w.top);bottom=Math.max(bottom,w.bottom);}}
  boolean accepts(Word w){float overlap=Math.min(bottom,w.bottom)-Math.max(top,w.top);return overlap>=Math.min(height,w.height())*.45f&&Math.abs(center-w.y())<=Math.max(height,w.height())*.65f;}
 }
 private static final class Segment {
  final int row;
  final List<Word> words=new ArrayList<>();
  float left,top,right,bottom,height;
  int id;
  Segment(int row){this.row=row;}
  void add(Word w){words.add(w);float n=words.size();height+=(w.height()-height)/n;if(n==1){left=w.left;top=w.top;right=w.right;bottom=w.bottom;}else{left=Math.min(left,w.left);top=Math.min(top,w.top);right=Math.max(right,w.right);bottom=Math.max(bottom,w.bottom);}}
  float width(){return right-left;}
 }
 private static final class Layout {
  final Object[] values;
  final Word[] words;
  final List<List<Integer>> groups;
  final int[] group,position;
  Layout(List<?> source){
   values=source.toArray();words=new Word[values.length];group=new int[values.length];position=new int[values.length];Arrays.fill(group,-1);
   List<Word> valid=new ArrayList<>(values.length);
   for(int i=0;i<values.length;i++){RectF box=bounds(values[i]);if(box!=null){words[i]=new Word(i,box);valid.add(words[i]);}}
   Collections.sort(valid,(a,b)->{int y=Float.compare(a.y(),b.y());return y==0?Float.compare(a.left,b.left):y;});
   List<Row> rows=new ArrayList<>();
   for(Word word:valid){
    Row best=null;float distance=Float.MAX_VALUE;
    for(int i=rows.size()-1;i>=0;i--){Row row=rows.get(i);if(row.bottom<word.top-Math.max(row.height,word.height()))break;if(row.accepts(word)&&Math.abs(row.center-word.y())<distance){best=row;distance=Math.abs(row.center-word.y());}}
    if(best==null){best=new Row();rows.add(best);}best.add(word);
   }
   Collections.sort(rows,(a,b)->Float.compare(a.center,b.center));
   List<List<Segment>> byRow=new ArrayList<>(rows.size());List<Segment> segments=new ArrayList<>();
   for(int r=0;r<rows.size();r++){
    Row row=rows.get(r);Collections.sort(row.words,(a,b)->{int x=Float.compare(a.left,b.left);return x==0?Integer.compare(a.index,b.index):x;});
    List<Segment> parts=new ArrayList<>();Segment part=null;
    for(Word word:row.words){
     // Normal spaces fit within a text height; an empty gutter creates a new local line.
     if(part==null || word.left-part.right>Math.max(part.height,word.height())*1.55f){part=new Segment(r);part.id=segments.size();segments.add(part);parts.add(part);}part.add(word);
    }
    byRow.add(parts);
   }
   int[] parent=new int[segments.size()];for(int i=0;i<parent.length;i++)parent[i]=i;
   for(int r=1;r<byRow.size();r++){
    List<Segment> previous=byRow.get(r-1),current=byRow.get(r);
    for(Segment lower:current){
     Segment best=null;float score=Float.MAX_VALUE;
     for(Segment upper:previous){
      if(!adjacent(upper,lower)||bridges(upper,current)||bridges(lower,previous))continue;
      float alignment=Math.min(Math.abs(upper.left-lower.left),Math.abs(upper.right-lower.right));
      float overlap=Math.max(0,Math.min(upper.right,lower.right)-Math.max(upper.left,lower.left));
      float next=alignment+Math.abs(upper.width()-lower.width())*.08f-overlap*.04f;
      if(next<score){best=upper;score=next;}
     }
     if(best!=null)parent[find(parent,lower.id)]=find(parent,best.id);
    }
   }
   Map<Integer,List<Word>> merged=new LinkedHashMap<>();
   for(Segment segment:segments)merged.computeIfAbsent(find(parent,segment.id),key->new ArrayList<>()).addAll(segment.words);
   List<List<Integer>> result=new ArrayList<>(merged.size());
   for(List<Word> local:merged.values()){
    // Segments were appended by visual row and horizontal position; no whole-screen re-scan is needed.
    List<Integer> indexes=new ArrayList<>(local.size());
    for(Word word:local)indexes.add(word.index);
    int id=result.size();for(int p=0;p<indexes.size();p++){int index=indexes.get(p);group[index]=id;position[index]=p;}
    result.add(Collections.unmodifiableList(indexes));
   }
   groups=Collections.unmodifiableList(result);
  }
  boolean matches(List<?> source){
   if(source.size()!=values.length)return false;
   int i=0;for(Object value:source)if(value!=values[i++])return false;
   return true;
  }
 }
 private static int find(int[] parent,int index){while(parent[index]!=index){parent[index]=parent[parent[index]];index=parent[index];}return index;}
 private static boolean adjacent(Segment upper,Segment lower){
  float h=Math.max(upper.height,lower.height);float gap=lower.top-upper.bottom;
  if(gap>h*1.5f || gap< -h*.5f)return false;
  float overlap=Math.min(upper.right,lower.right)-Math.max(upper.left,lower.left);
  float edge=Math.min(Math.abs(upper.left-lower.left),Math.abs(upper.right-lower.right));
  return overlap>=Math.min(upper.width(),lower.width())*.45f || edge<=h*.7f&&overlap>0;
 }
 private static boolean bridges(Segment segment,List<Segment> neighbors){
  int overlaps=0;
  for(Segment other:neighbors){
   float overlap=Math.min(segment.right,other.right)-Math.max(segment.left,other.left);
   if(overlap>=Math.min(segment.width(),other.width())*.45f && ++overlaps>1)return true;
  }
  return false;
 }
 private static synchronized Layout layout(List<?> words){
  if(words==null)return null;
  if(cached==null || !cached.matches(words))cached=new Layout(words);
  return cached;
 }
 private static boolean valid(Layout layout,int index){return layout!=null&&index>=0&&index<layout.values.length&&layout.group[index]>=0;}

 /** The selected paragraph's word range, never the words between two full-screen indices. */
 public static ArrayList<Object> select(List<?> words,int start,int end){
  Layout layout=layout(words);ArrayList<Object> result=new ArrayList<>();
  if(!valid(layout,start)||!valid(layout,end))return result;
  end=constrain(layout,start,end);
  List<Integer> local=layout.groups.get(layout.group[start]);
  int from=Math.min(layout.position[start],layout.position[end]),to=Math.max(layout.position[start],layout.position[end]);
  for(int i=from;i<=to;i++)result.add(layout.values[local.get(i)]);
  return result;
 }
 /** A dragged handle remains in the same paragraph as its fixed handle. */
 public static int constrain(List<?> words,int anchor,int candidate){return constrain(layout(words),anchor,candidate);}
 private static int constrain(Layout layout,int anchor,int candidate){
  if(!valid(layout,anchor)||!valid(layout,candidate))return anchor;
  if(layout.group[anchor]==layout.group[candidate])return candidate;
  Word target=layout.words[candidate];int nearest=anchor;float distance=Float.MAX_VALUE,vertical=Float.MAX_VALUE;
  for(int index:layout.groups.get(layout.group[anchor])){
   Word word=layout.words[index];float gap=Math.max(0,Math.max(word.top-target.bottom,target.top-word.bottom));
   float dx=word.x()-target.x(),dy=word.y()-target.y(),d=dx*dx+dy*dy;
   // An indented line must not pull a sideways drag to the preceding or following line.
   if(gap<vertical || gap==vertical&&d<distance){vertical=gap;distance=d;nearest=index;}
  }
  return nearest;
 }
 /** Find can join only words belonging to one local paragraph. Indices address the original list. */
 public static List<List<Integer>> groups(List<?> words){Layout layout=layout(words);return layout==null?Collections.emptyList():layout.groups;}
 public static synchronized void release(){cached=null;}
 public static boolean sameRegion(List<?> words,int a,int b){Layout layout=layout(words);return valid(layout,a)&&valid(layout,b)&&layout.group[a]==layout.group[b];}
}
