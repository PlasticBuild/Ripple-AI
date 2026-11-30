package com.plasticbuild.ripple;

import android.content.*;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import org.json.*;

/** Per-overlay screen/orientation rules. Settings always load the complete list. */
public final class OverlayRules {
    private static boolean migrating;
    public static boolean isMigrating(){return migrating;}
    static final String[] IDS={"outer_portrait","outer_landscape","inner_portrait","inner_landscape"};
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("overlay_prefs",0);}
    public static int active(DisplayMetrics m){return (Math.min(m.widthPixels,m.heightPixels)/Math.max(.1f,m.density)>=600?2:0)+(m.widthPixels>m.heightPixels?1:0);}
    public static int active(Context c){return active(ActivationDisplays.currentMetrics(c));}
    public static boolean matches(Context c,int screen,int orientation){return matches(c,active(ActivationDisplays.currentMetrics(c)),screen,orientation);}
    public static boolean matches(Context c,int active,int screen,int orientation){
        // Imported screen-specific profiles remain usable on a nonfoldable phone.
        // Preserve their saved targeting so it still applies on a foldable later.
        return matches(active,FoldableDevice.supportsDisplayTargeting(c)?screen:0,orientation);
    }
    public static boolean matches(int active,int screen,int orientation){return (screen==0||screen==(active/2+1))&&(orientation==0||orientation==(active%2+1));}
    static void observe(Context c,DisplayMetrics m){
        if(m.widthPixels<=0||m.heightPixels<=0)return;
        SharedPreferences p=prefs(c);String key="fold_seen_"+IDS[active(m)];
        if(p.getInt(key+"_width",0)!=m.widthPixels||p.getInt(key+"_height",0)!=m.heightPixels||p.getInt(key+"_density",0)!=m.densityDpi)
            p.edit().putInt(key+"_width",m.widthPixels).putInt(key+"_height",m.heightPixels).putInt(key+"_density",m.densityDpi).apply();
    }
    public static float targetDensity(Context c,int screen,int orientation){
        DisplayMetrics m=ActivationDisplays.currentMetrics(c);int current=active(m);
        int panel=screen==0?current/2:screen-1;
        if(panel==current/2)return m.density;
        SharedPreferences p=prefs(c);int id=panel*2+(orientation==0?current%2:orientation-1);
        int dpi=p.getInt("fold_seen_"+IDS[id]+"_density",p.getInt("fold_seen_"+IDS[id^1]+"_density",0));
        return dpi>0?dpi/160f:m.density;
    }
    public static int[] targetSize(Context c,int screen,int orientation){
        DisplayMetrics m=ActivationDisplays.currentMetrics(c);int current=active(m);
        int id=(screen==0?current/2:screen-1)*2+(orientation==0?current%2:orientation-1);
        // The active panel's live resolution wins over observations from before a
        // resolution/density change. Its other orientation uses the same pixels.
        // Cached dimensions are needed only for a currently folded-away panel.
        if(id/2==current/2)return id%2==current%2
            ?new int[]{m.widthPixels,m.heightPixels}:new int[]{m.heightPixels,m.widthPixels};
        SharedPreferences p=prefs(c);String key="fold_seen_"+IDS[id];int w=p.getInt(key+"_width",0),h=p.getInt(key+"_height",0);
        if(w>0&&h>0)return new int[]{w,h};
        key="fold_seen_"+IDS[id^1];w=p.getInt(key+"_width",0);h=p.getInt(key+"_height",0);
        if(w>0&&h>0)return new int[]{h,w};
        int shortSide=Math.min(m.widthPixels,m.heightPixels),longSide=Math.max(m.widthPixels,m.heightPixels);
        if(id/2!=current/2)shortSide=id>=2?shortSide*2:Math.max(1,shortSide/2);
        w=Math.min(shortSide,longSide);h=Math.max(shortSide,longSide);
        return id%2==0?new int[]{w,h}:new int[]{h,w};
    }
    public static int[] newOverlayGeometry(Context c){
        DisplayMetrics m=ActivationDisplays.currentMetrics(c);
        int[] area=OverlayDefaults.bottomCenter(m.widthPixels,m.heightPixels,m.density);
        // Use the fixed dp default on every display. System-bar and IME insets
        // must not enlarge or move new activation overlays.
        return new int[]{area[0],area[1],area[2],area[3],Math.max(1,m.widthPixels),Math.max(1,m.heightPixels)};
    }
    static JSONObject defaultConfig(Context c)throws JSONException{
        int[] area=newOverlayGeometry(c);
        JSONObject segment=new JSONObject().put("width",area[0]).put("height",area[1]).put("xOffset",area[2]).put("yOffset",area[3])
            .put("ruleReferenceWidth",area[4]).put("ruleReferenceHeight",area[5]).put("heightDp",40)
            .put("gestures",new JSONObject().put("LONG_PRESS","CTS_AUTO")).put("gestureData",new JSONObject());
        return new JSONObject().put("isEnabled",true).put("isEnabledInLandscape",true).put("isVisible",false)
            .put("activeSegmentIndex",-1).put("segments",new JSONArray().put(segment));
    }
    static String permanent(String raw){
        if(raw==null)return null;
        try{return new JSONObject(raw).put("isEnabled",true).put("isVisible",false).toString();}
        catch(JSONException e){return raw;}
    }
    public static String load(Context c,SharedPreferences ignored){
        SharedPreferences p=prefs(c);String raw=p.getString("overlay_config",null);
        if(raw!=null&&p.getBoolean("overlay_rules_v19",false)){
            if(p.getBoolean("overlay_always_enabled_v26",false))return raw;
            migrating=true;
            try{
                raw=permanent(raw);
                p.edit().putString("overlay_config",raw).putBoolean("overlay_always_enabled_v26",true).apply();
                return raw;
            }finally{migrating=false;}
        }
        migrating=true;
        try{
            JSONObject config=raw==null?defaultConfig(c):new JSONObject(raw);
            DisplayMetrics m=ActivationDisplays.currentMetrics(c);observe(c,m);
            if(p.getBoolean("foldable_mode",false)){
                JSONArray merged=new JSONArray();boolean visible=false,enabled=false;
                for(int id=0;id<4;id++){
                    String saved=p.getString("overlay_config_"+IDS[id],null);
                    if(saved==null)continue;
                    JSONObject old=new JSONObject(saved);JSONArray segments=old.getJSONArray("segments");
                    visible|=old.optBoolean("isVisible",false);enabled|=old.optBoolean("isEnabled",true);
                    for(int i=0;i<segments.length();i++){
                        JSONObject segment=segments.getJSONObject(i);int[] size=targetSize(c,id/2+1,id%2+1);
                        segment.put("targetScreen",id/2+1).put("targetOrientation",id%2+1)
                            .put("ruleReferenceWidth",p.getInt("fold_reference_"+IDS[id]+"_width",size[0]))
                            .put("ruleReferenceHeight",p.getInt("fold_reference_"+IDS[id]+"_height",size[1]));
                        merged.put(segment);
                    }
                }
                if(merged.length()>0)config.put("segments",merged).put("isVisible",visible).put("isEnabled",enabled);
            }
            JSONArray segments=config.getJSONArray("segments");
            for(int i=0;i<segments.length();i++){
                JSONObject segment=segments.getJSONObject(i);
                if(!segment.has("targetScreen"))segment.put("targetScreen",0);
                if(!segment.has("targetOrientation"))segment.put("targetOrientation",config.optBoolean("isEnabledInLandscape",false)?0:1);
            }
            config.put("isEnabledInLandscape",true).put("activeSegmentIndex",-1);
            raw=permanent(config.toString());
            p.edit().putString("overlay_config",raw).putBoolean("overlay_rules_v19",true).putBoolean("overlay_always_enabled_v26",true).putBoolean("foldable_mode",false).apply();
            return raw;
        }catch(JSONException e){return raw;} // Preserve malformed input; original manager has its normal safe fallback.
        finally{migrating=false;}
    }
    public static void saveCurrent(Context c,String raw){
        try{
            JSONObject config=new JSONObject(raw);JSONArray segments=config.getJSONArray("segments");
            DisplayMetrics m=ActivationDisplays.currentMetrics(c);
            for(int i=0;i<segments.length();i++){
                JSONObject segment=segments.getJSONObject(i);
                // Keep the geometry's coordinate system stable when toggling, reordering,
                // removing another overlay or editing its activation gestures.
                if(segment.optInt("ruleReferenceWidth",0)<=0||segment.optInt("ruleReferenceHeight",0)<=0)
                    segment.put("ruleReferenceWidth",m.widthPixels).put("ruleReferenceHeight",m.heightPixels);
            }
            config.put("isEnabled",true).put("isVisible",false).put("isEnabledInLandscape",true);
            prefs(c).edit().putString("overlay_config",config.toString()).putBoolean("overlay_rules_v19",true).putBoolean("overlay_always_enabled_v26",true).apply();
        }catch(JSONException e){throw new IllegalArgumentException("Invalid overlay configuration",e);}
    }
    public static void fit(Context c,WindowManager.LayoutParams geometry,int referenceWidth,int referenceHeight){
        DisplayMetrics m=ActivationDisplays.currentMetrics(c);
        ActivationDisplays.fit(geometry,referenceWidth>0?referenceWidth:m.widthPixels,referenceHeight>0?referenceHeight:m.heightPixels,m.widthPixels,m.heightPixels);
    }
}
