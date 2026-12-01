package com.plasticbuild.ripple;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import java.util.List;

/** Bounded scan of uniform background; other source and painted regions are hard barriers. */
final class TranslationRegionExpansion {
    static final class Scratch {int remaining=2_000_000;int[] row=new int[0],inside=new int[0],column=new int[0],columnInside=new int[0];}
    static Rect available(Bitmap image,Rect source,float height,int background,List<Rect> originals,int index,List<Rect> painted,Scratch scratch){
        Rect unchanged=new Rect(source);
        if(image.isRecycled()||source.isEmpty()||source.left<0||source.top<0||source.right>image.getWidth()||source.bottom>image.getHeight()||source.width()>8192||source.height()>8192||!Float.isFinite(height)||height<=0||index<0||index>=originals.size()||!source.equals(originals.get(index))||Color.alpha(background)!=255)return unchanged;
        int reach=(int)Math.min(256d,Math.ceil(height*4d));
        int top=Math.max(0,source.top-reach),bottom=Math.min(image.getHeight(),source.bottom+reach);
        for(int i=0;i<originals.size();i++)if(i!=index){Rect box=originals.get(i);if(overlapsX(source,box)){if(overlapsY(source,box))return unchanged;if(box.bottom<=source.top)top=Math.max(top,box.bottom+2);else bottom=Math.min(bottom,box.top-2);}}
        for(Rect box:painted)if(overlapsX(source,box)){if(overlapsY(source,box))return unchanged;if(box.bottom<=source.top)top=Math.max(top,box.bottom+2);else bottom=Math.min(bottom,box.top-2);}
        top=Math.min(source.top,top);bottom=Math.max(source.bottom,bottom);
        if(scratch.row.length<source.width())scratch.row=new int[source.width()];
        Rect expanded=new Rect(source);
        expanded.top-=scan(image,source,source.top-1,-1,source.top-top,background,scratch);
        expanded.bottom+=scan(image,source,source.bottom,1,bottom-source.bottom,background,scratch);
        // Expand into this label's uniform text area, never across another text
        // region or the nonuniform product image beside it.
        int left=Math.max(0,source.left-reach),right=Math.min(image.getWidth(),source.right+reach);
        for(int i=0;i<originals.size();i++)if(i!=index){Rect box=originals.get(i);if(overlapsY(expanded,box)){
            if(overlapsX(expanded,box))return unchanged;
            if(box.right<=expanded.left)left=Math.max(left,box.right+2);else right=Math.min(right,box.left-2);
        }}
        for(Rect box:painted)if(overlapsY(expanded,box)){
            if(overlapsX(expanded,box))return unchanged;
            if(box.right<=expanded.left)left=Math.max(left,box.right+2);else right=Math.min(right,box.left-2);
        }
        if(expanded.height()>8192)return unchanged;
        if(scratch.column.length<expanded.height())scratch.column=new int[expanded.height()];
        expanded.left-=scanColumns(image,expanded,source.left-1,-1,source.left-left,background,scratch);
        expanded.right+=scanColumns(image,expanded,source.right,1,right-source.right,background,scratch);
        return Thread.currentThread().isInterrupted()?unchanged:expanded;
    }
    private static int scanColumns(Bitmap image,Rect box,int first,int direction,int maxColumns,int background,Scratch scratch){
        if(scratch.columnInside.length<box.height())scratch.columnInside=new int[box.height()];
        return scanAxis(image,box,first,direction,maxColumns,background,scratch,true,scratch.column,scratch.columnInside);
    }
    private static boolean overlapsX(Rect a,Rect b){return b!=null&&!b.isEmpty()&&b.right>a.left&&b.left<a.right;}
    private static boolean overlapsY(Rect a,Rect b){return b!=null&&!b.isEmpty()&&b.top<a.bottom&&b.bottom>a.top;}
    static boolean matches(int pixel,int background){return Color.alpha(pixel)==255&&Math.abs(Color.red(pixel)-Color.red(background))<=8&&Math.abs(Color.green(pixel)-Color.green(background))<=8&&Math.abs(Color.blue(pixel)-Color.blue(background))<=8;}
    private static boolean read(Bitmap image,Rect box,int at,int[] line,Scratch scratch,boolean columns){
        int length=columns?box.height():box.width();
        if(Thread.currentThread().isInterrupted()||scratch.remaining<length)return false;
        scratch.remaining-=length;
        if(columns)image.getPixels(line,0,1,at,box.top,1,length);
        else image.getPixels(line,0,length,box.left,at,length,1);
        return true;
    }
    private static boolean uniform(int[] row,int width,int background){for(int x=0;x<width;x++)if(!matches(row[x],background))return false;return true;}
    private static int scan(Bitmap image,Rect box,int first,int direction,int maxRows,int background,Scratch scratch){
        if(scratch.inside.length<box.width())scratch.inside=new int[box.width()];
        return scanAxis(image,box,first,direction,maxRows,background,scratch,false,scratch.row,scratch.inside);
    }
    private static int scanAxis(Bitmap image,Rect box,int first,int direction,int maximum,int background,Scratch scratch,boolean columns,int[] line,int[] inside){
        int length=columns?box.height():box.width(),count=0;
        while(count<maximum){
            if(!read(image,box,first+direction*count,line,scratch,columns))break;
            if(uniform(line,length,background)){count++;continue;}
            // Tight OCR boxes can exclude several antialiased/shadow pixels.
            // Forgive only an initial, bounded fringe connected inward to the
            // measured glyphs, and only if it ends in a clean background line.
            // A new object after any clean line remains an immediate hard stop.
            if(count!=0||maximum<2||!read(image,box,first-direction,inside,scratch,columns))break;
            int limit=Math.min(8,maximum-1);boolean cleared=false;
            for(int fringe=0;fringe<limit;fringe++){
                if(!supportedFringe(line,inside,length,background))return 0;
                System.arraycopy(line,0,inside,0,length);
                if(!read(image,box,first+direction*(fringe+1),line,scratch,columns))return 0;
                if(uniform(line,length,background)){count=fringe+2;cleared=true;break;}
            }
            if(!cleared)return 0;
        }
        return count;
    }
    private static boolean supportedFringe(int[] outside,int[] inside,int length,int background){
        int fringe=0,maximum=Math.max(8,length/3);
        for(int x=0;x<length;x++){
            if(Color.alpha(outside[x])!=255)return false;
            if(matches(outside[x],background))continue;
            if(++fringe>maximum)return false;
            boolean connected=false;
            for(int near=Math.max(0,x-1);near<=Math.min(length-1,x+1);near++)
                if(Color.alpha(inside[near])==255&&!matches(inside[near],background)){connected=true;break;}
            if(!connected)return false;
        }
        return fringe>0;
    }
}
