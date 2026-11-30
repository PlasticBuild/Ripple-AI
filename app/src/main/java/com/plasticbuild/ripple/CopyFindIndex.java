package com.plasticbuild.ripple;

import java.util.*;

/** Find matches are mapped back to the original word boxes within one local paragraph. */
public final class CopyFindIndex {
 private CopyFindIndex(){}
 public static final class Hit {
  public final int[] indices;
  public final int startIndex,endIndex;
  public final String text;
  Hit(int[] indices,int startIndex,int endIndex,String text){this.indices=indices;this.startIndex=startIndex;this.endIndex=endIndex;this.text=text;}
 }
 public static List<Hit> matches(List<?> words,String query){
  if(words==null || words.isEmpty() || query==null || query.trim().isEmpty())return Collections.emptyList();
  // Keep each query tied to one immutable membership snapshot if OCR updates the view list.
  List<?> source=Arrays.asList(words.toArray());List<Hit> hits=new ArrayList<>();
  for(List<Integer> group:CopySelection.groups(source)){
   List<Object> paragraph=new ArrayList<>(group.size());
   for(int index:group)paragraph.add(source.get(index));
   CopyOcr.IndexedText indexed=CopyOcr.indexedText(paragraph);
   // A visually wrapped phrase uses spaces in the Find field; keep character offsets unchanged.
   String searchable=indexed.text.replace('\n',' ').replace('\r',' ');
   String needle=query.replace('\n',' ').replace('\r',' ');
   for(FindText.Match match:FindText.matches(searchable,needle)){
    List<Integer> sourceIndices=new ArrayList<>();int first=-1,last=-1;
    // Native handles address visual paragraph order; text offsets address logical bidi order.
    for(int i=0;i<group.size();i++)if(indexed.starts[i]>=0 && indexed.ends[i]>match.start && indexed.starts[i]<match.end){
     int original=group.get(i);if(first<0)first=original;last=original;sourceIndices.add(original);
    }
    if(sourceIndices.isEmpty())continue;
    int[] indices=new int[sourceIndices.size()];for(int i=0;i<indices.length;i++)indices[i]=sourceIndices.get(i);
    hits.add(new Hit(indices,first,last,indexed.text.substring(match.start,match.end)));
   }
  }
  return Collections.unmodifiableList(hits);
 }
}
