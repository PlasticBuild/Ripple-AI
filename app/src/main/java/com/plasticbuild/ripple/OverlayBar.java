package com.plasticbuild.ripple;

import android.content.Context;
import android.util.DisplayMetrics;
import java.util.Arrays;
import org.json.*;

/** Logical toolbar widths; stored in dp independently of activation-area geometry. */
public final class OverlayBar {
    public static final int DEFAULT_WIDTH=480,MIN_WIDTH=320,MAX_WIDTH=1200;
    private static String cachedConfig;
    private static boolean cachedFoldable;
    private static int[] cachedWidths={DEFAULT_WIDTH,DEFAULT_WIDTH,DEFAULT_WIDTH,DEFAULT_WIDTH};
    public static int normalize(int width){return width<=0?DEFAULT_WIDTH:Math.max(MIN_WIDTH,Math.min(MAX_WIDTH,width));}
    static int[] resolve(String raw){
        return resolve(raw,true);
    }
    static int[] resolve(String raw,boolean foldable){
        int[] widths={DEFAULT_WIDTH,DEFAULT_WIDTH,DEFAULT_WIDTH,DEFAULT_WIDTH};
        if(raw==null)return widths;
        int[] best={-1,-1,-1,-1};
        try{
            JSONArray segments=new JSONObject(raw).getJSONArray("segments");
            for(int i=0;i<segments.length();i++){
                JSONObject segment=segments.getJSONObject(i);
                int screen=foldable?segment.optInt("targetScreen",0):0,orientation=segment.optInt("targetOrientation",0);
                int specificity=(screen==0?0:1)+(orientation==0?0:1);
                int landscape=normalize(segment.optInt("toolbarWidthDp",0));
                int portrait=segment.optInt("toolbarPortraitWidthDp",0);
                portrait=portrait>0?normalize(portrait):landscape;
                for(int state=0;state<widths.length;state++){
                    if(specificity>best[state] && OverlayRules.matches(state,screen,orientation)){
                        best[state]=specificity;widths[state]=state%2==0?portrait:landscape;
                    }
                }
            }
        }catch(JSONException e){Arrays.fill(widths,DEFAULT_WIDTH);}
        return widths;
    }
    static int choose(String raw,int state){return state>=0&&state<4?resolve(raw)[state]:DEFAULT_WIDTH;}
    public static float frameWidth(Context c){
        DisplayMetrics m=ActivationDisplays.currentMetrics(c);
        String raw=OverlayRules.load(c,null);
        boolean foldable=FoldableDevice.supportsDisplayTargeting(c);
        if(!same(raw,cachedConfig)||foldable!=cachedFoldable){cachedWidths=resolve(raw,foldable);cachedConfig=raw;cachedFoldable=foldable;}
        // Existing horizontal padding is outside the glass surface (12dp each side).
        // Compose constrains this requested width to its actual inset-safe space.
        return cachedWidths[OverlayRules.active(m)]+24f;
    }
    static boolean same(String a,String b){return a==b||(a!=null&&a.equals(b));}
}
